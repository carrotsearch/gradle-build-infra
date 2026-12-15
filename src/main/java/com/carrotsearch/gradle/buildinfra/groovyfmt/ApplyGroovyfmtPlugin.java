package com.carrotsearch.gradle.buildinfra.groovyfmt;

import com.carrotsearch.gradle.buildinfra.AbstractPlugin;
import com.carrotsearch.gradle.buildinfra.buildoptions.BuildOptionsExtension;
import com.carrotsearch.gradle.buildinfra.misc.ApplyRegisterCommonTasksPlugin;
import io.github.costajohnt.groovyfmt.GroovyfmtExtension;
import io.github.costajohnt.groovyfmt.GroovyfmtPlugin;
import io.github.costajohnt.groovyfmt.GroovyfmtTask;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import javax.inject.Inject;
import org.gradle.api.Project;
import org.gradle.api.problems.Problems;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.TaskContainer;

/**
 * Formatting and linting of gradle scripts using <a
 * href="https://github.com/costajohnt/groovyfmt">groovyfmt</a>. Applied to the root project only;
 * it covers the gradle scripts of all projects.
 */
public class ApplyGroovyfmtPlugin extends AbstractPlugin {
  /** Config files groovyfmt looks for. */
  private static final List<String> CONFIG_FILES = List.of(".groovyfmt.toml", "groovyfmt.toml");

  /** The indent used when the root project has no groovyfmt config file. */
  private static final String DEFAULT_INDENT = "2";

  public static final String TASK_LINT_FIX = "groovyfmtLintFix";

  @Inject
  public ApplyGroovyfmtPlugin(Problems problems) {
    super(problems);
  }

  @Override
  public void apply(Project project) {
    pluginAppliedToRootProject(project);

    var buildOptions = project.getExtensions().getByType(BuildOptionsExtension.class);
    failIfDeprecatedOptionUsed(buildOptions, "buildinfra.spotlessGradleGroovyScripts");
    failIfDeprecatedOptionUsed(buildOptions, "buildinfra.spotless.gradleScripts");

    // Root-scoped plugins are applied before the common tasks ('tidy') are registered.
    project.getPlugins().apply(ApplyRegisterCommonTasksPlugin.class);

    // This registers groovyfmtCheck, groovyfmtLint and groovyfmtFormat and
    // attaches the first two to 'check' (the lifecycle plugin provides it).
    project.getPlugins().apply("lifecycle-base");
    project.getPlugins().apply(GroovyfmtPlugin.class);

    // Replace these tasks with their quiet variants: nothing is printed if there is nothing to
    // report and the output of a failed run is displayed in one piece (groovyfmt lists files
    // on stdout and prints summaries to stderr, which end up far apart in CI logs). The
    // replacements keep the plugin's configuration applied to all tasks of this type.
    var tasks = project.getTasks();
    replaceWithQuietTask(
        tasks,
        "groovyfmtFormat",
        "format",
        "formatting",
        "Formats gradle scripts in place with groovyfmt.");
    replaceWithQuietTask(
        tasks,
        "groovyfmtCheck",
        "check",
        "verification",
        "Lists gradle scripts that groovyfmt would reformat and fails if there are any.");
    replaceWithQuietTask(
        tasks,
        "groovyfmtLint",
        "lint",
        "verification",
        "Reports groovyfmt lint violations in gradle scripts and fails if there are any.");
    for (String name : List.of("groovyfmtCheck", "groovyfmtLint")) {
      tasks.named(name).configure(task -> task.mustRunAfter("groovyfmtFormat"));
    }

    var ext = project.getExtensions().getByType(GroovyfmtExtension.class);

    // Only gradle scripts are covered, not everything groovyfmt would find in the project tree.
    Provider<List<String>> gradleScripts = project.provider(() -> collectGradleScripts(project));
    ext.getPaths().convention(gradleScripts);

    // Keep the two-space indent convention unless the project has its own configuration.
    File rootDir = project.getProjectDir();
    if (CONFIG_FILES.stream().noneMatch(name -> new File(rootDir, name).isFile())) {
      ext.getArgs().convention(List.of("--indent", DEFAULT_INDENT));
    }

    // Add a task applying automatic corrections to those lint violations that can
    // be corrected. The task fails if any violations remain.
    var lintFixTask =
        tasks.register(
            TASK_LINT_FIX,
            QuietGroovyfmtTask.class,
            task -> {
              task.setGroup("formatting");
              task.setDescription(
                  "Fixes groovyfmt lint violations that can be fixed automatically and"
                      + " fails if any violations remain.");
              task.getMode().set("lint");
              task.getArgs().add("--fix");
            });

    // lint fixes first, then formatting, then any validation tasks.
    for (String name : List.of("groovyfmtFormat", "groovyfmtCheck", "groovyfmtLint")) {
      tasks.named(name).configure(task -> task.mustRunAfter(lintFixTask));
    }

    tasks.named("tidy").configure(task -> task.dependsOn(lintFixTask, "groovyfmtFormat"));

    // groovyfmt is a native binary, only available for certain platforms. Skip
    // groovyfmt tasks elsewhere (with a warning).
    var providers = project.getProviders();
    String osName = providers.systemProperty("os.name").get();
    String osArch = providers.systemProperty("os.arch").get();
    boolean supportedPlatform = isSupportedPlatform(osName, osArch);

    tasks
        .withType(GroovyfmtTask.class)
        .configureEach(
            task -> {
              // With no paths, groovyfmt would process the entire project tree.
              Provider<Boolean> hasScripts = gradleScripts.map(paths -> !paths.isEmpty());
              task.onlyIf("there are gradle scripts to process", t -> hasScripts.get());

              if (!supportedPlatform) {
                task.onlyIf(
                    "groovyfmt is available for this platform",
                    t -> {
                      t.getLogger()
                          .warn(
                              "WARNING: groovyfmt is not available for this platform ({}, {}),"
                                  + " skipping gradle script formatting task {}. CI checks"
                                  + " may not pass if you have formatting differences.",
                              osName,
                              osArch,
                              t.getPath());
                      return false;
                    });
              }
            });
  }

  private static void replaceWithQuietTask(
      TaskContainer tasks, String name, String mode, String group, String description) {
    // The replaced task must not be realized (and it isn't: it has just been registered).
    var replacement = tasks.replace(name, QuietGroovyfmtTask.class);
    replacement.setGroup(group);
    replacement.setDescription(description);
    replacement.getMode().set(mode);
  }

  /**
   * Returns {@code *.gradle} scripts in each project's directory and anything under the root
   * project's {@code gradle/} folder, relative to the root project's directory.
   */
  private static List<String> collectGradleScripts(Project rootProject) {
    Path rootDir = rootProject.getProjectDir().toPath();

    Set<Path> projectDirs = new LinkedHashSet<>();
    rootProject.getAllprojects().forEach(p -> projectDirs.add(p.getProjectDir().toPath()));

    Set<Path> scripts = new TreeSet<>();
    try {
      for (Path dir : projectDirs) {
        collect(dir, 1, scripts);
      }
      collect(rootDir.resolve("gradle"), Integer.MAX_VALUE, scripts);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }

    List<String> result = new ArrayList<>();
    for (Path script : scripts) {
      result.add(
          script.startsWith(rootDir) ? rootDir.relativize(script).toString() : script.toString());
    }
    return result;
  }

  private static void collect(Path dir, int maxDepth, Set<Path> scripts) throws IOException {
    if (!Files.isDirectory(dir)) {
      return;
    }
    try (Stream<Path> stream = Files.walk(dir, maxDepth)) {
      stream
          .filter(p -> p.getFileName().toString().endsWith(".gradle") && Files.isRegularFile(p))
          .forEach(scripts::add);
    }
  }

  /** This mirrors the set of platforms groovyfmt publishes its binaries for. */
  static boolean isSupportedPlatform(String osName, String osArch) {
    String os = osName.toLowerCase(Locale.ROOT);
    String arch = osArch.toLowerCase(Locale.ROOT);
    boolean x64 = Set.of("x86_64", "amd64").contains(arch);
    boolean arm64 = Set.of("aarch64", "arm64").contains(arch);
    if (os.equals("linux") || os.startsWith("mac")) {
      return x64 || arm64;
    }
    return os.startsWith("windows") && x64;
  }
}

package com.carrotsearch.gradle.buildinfra.googlejavaformat;

import com.carrotsearch.gradle.buildinfra.AbstractPlugin;
import com.carrotsearch.gradle.buildinfra.misc.ApplyRegisterCommonTasksPlugin;
import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.TreeSet;
import javax.inject.Inject;
import org.gradle.api.Project;
import org.gradle.api.artifacts.VersionCatalogsExtension;
import org.gradle.api.artifacts.VersionConstraint;
import org.gradle.api.file.FileTree;
import org.gradle.api.plugins.JavaBasePlugin;
import org.gradle.api.problems.Problems;
import org.gradle.api.tasks.SourceSetContainer;
import org.gradle.api.tasks.compile.JavaCompile;

/**
 * Formats Java sources using <a
 * href="https://github.com/google/google-java-format">google-java-format</a> ({@code tidy}) and
 * verifies they are formatted ({@code check}).
 */
public class ApplyGoogleJavaFormatPlugin extends AbstractPlugin {
  public static final String TASK_APPLY = "applyGoogleJavaFormat";
  public static final String TASK_CHECK = "checkGoogleJavaFormat";

  /** The configuration google-java-format is resolved from. */
  public static final String CONFIGURATION = "googleJavaFormat";

  private static final String DEFAULT_LICENSE_HEADER = "gradle/spotless/license-header.txt";

  @Inject
  public ApplyGoogleJavaFormatPlugin(Problems problems) {
    super(problems);
  }

  @Override
  public void apply(Project project) {
    project.getPlugins().apply(ApplyRegisterCommonTasksPlugin.class);

    var gjfVersion = getGoogleJavaFormatVersion(project.getRootProject());

    var ext =
        project
            .getExtensions()
            .create(GoogleJavaFormatExtension.NAME, GoogleJavaFormatExtension.class);

    ext.getAllowWildcardImports().convention(false);

    var defaultLicenseHeader =
        project.getRootProject().getLayout().getProjectDirectory().file(DEFAULT_LICENSE_HEADER);
    if (defaultLicenseHeader.getAsFile().exists()) {
      ext.getLicenseHeaderFile().convention(defaultLicenseHeader);
    }

    project
        .getPlugins()
        .withType(JavaBasePlugin.class, plugin -> configureJavaProject(project, ext, gjfVersion));
  }

  private void configureJavaProject(
      Project project, GoogleJavaFormatExtension ext, String gjfVersion) {
    var formatterClasspath =
        project
            .getConfigurations()
            .create(
                CONFIGURATION,
                conf -> {
                  conf.setDescription("google-java-format and its dependencies.");
                  conf.setCanBeConsumed(false);
                  conf.defaultDependencies(
                      deps ->
                          deps.add(
                              project
                                  .getDependencies()
                                  .create(
                                      "com.google.googlejavaformat:google-java-format:"
                                          + gjfVersion)));
                });

    var sourceFiles = project.files(project.provider(() -> collectJavaSources(project, ext)));

    // Both tasks share the states of files known to be formatted.
    var fileStates = project.getLayout().getBuildDirectory().file("gjf/file-states.json");
    var colorizedOutput =
        project.getProviders().environmentVariable("CI").map(v -> false).orElse(true);

    var tasks = project.getTasks();
    var applyTask =
        tasks.register(
            TASK_APPLY,
            GoogleJavaFormatTask.class,
            task -> {
              task.setGroup("formatting");
              task.setDescription("Formats Java sources using google-java-format.");
            });

    var checkTask =
        tasks.register(
            TASK_CHECK,
            GoogleJavaFormatTask.class,
            task -> {
              task.setGroup("verification");
              task.setDescription("Verifies Java sources are formatted with google-java-format.");
              task.getCheckOnly().set(true);
              task.mustRunAfter(applyTask);
            });

    for (var t : List.of(applyTask, checkTask)) {
      t.configure(
          task -> {
            task.getSourceFiles().from(sourceFiles);
            task.getFormatterClasspath().from(formatterClasspath);
            task.getLicenseHeaderFile().convention(ext.getLicenseHeaderFile());
            task.getAllowWildcardImports().convention(ext.getAllowWildcardImports());
            task.getFormatterVersion().set(gjfVersion);
            task.getFileStateCache().set(fileStates);
            task.getColorizedOutput().set(colorizedOutput);
          });
    }

    tasks.withType(JavaCompile.class).configureEach(task -> task.mustRunAfter(applyTask));
    tasks.named("tidy").configure(task -> task.dependsOn(applyTask));
    tasks.named("check").configure(task -> task.dependsOn(checkTask));
  }

  /**
   * Java sources of all source sets, with the exception of anything under the build directory
   * (generated sources) and files excluded explicitly.
   */
  private static List<FileTree> collectJavaSources(Project project, GoogleJavaFormatExtension ext) {
    Path projectDir = project.getProjectDir().toPath();
    Path buildDir = project.getLayout().getBuildDirectory().get().getAsFile().toPath();
    List<String> excludes = ext.getExcludes().get();

    var srcDirs = new TreeSet<File>();
    project
        .getExtensions()
        .getByType(SourceSetContainer.class)
        .forEach(sourceSet -> srcDirs.addAll(sourceSet.getAllJava().getSrcDirs()));

    List<FileTree> trees = new ArrayList<>();
    for (File srcDir : srcDirs) {
      Path srcPath = srcDir.toPath();
      if (srcPath.startsWith(buildDir)) {
        continue;
      }

      if (srcPath.startsWith(projectDir) && !srcPath.equals(projectDir)) {
        // Exclusion patterns are relative to the project's directory.
        String relative =
            projectDir.relativize(srcPath).toString().replace(File.separatorChar, '/');
        trees.add(
            project.fileTree(
                projectDir.toFile(),
                tree -> {
                  tree.include(relative + "/**/*.java");
                  tree.exclude(excludes);
                }));
      } else {
        trees.add(project.fileTree(srcDir, tree -> tree.include("**/*.java")));
      }
    }
    return trees;
  }

  private String getGoogleJavaFormatVersion(Project rootProject) {
    VersionCatalogsExtension versionCatalogsExtension =
        rootProject.getExtensions().findByType(VersionCatalogsExtension.class);

    if (versionCatalogsExtension == null) {
      throw reportError(
          "version-catalogs-missing",
          "VersionCatalogsExtension missing in project: " + rootProject.getPath());
    }

    Optional<VersionConstraint> gjfVersion =
        versionCatalogsExtension.named("libs").findVersion("googleJavaFormat");

    if (gjfVersion.isEmpty()) {
      throw reportError(
          "conventions-google-java-format-missing",
          "googleJavaFormat version must be declared in the 'versions' section of versions.toml");
    }

    return gjfVersion.get().toString();
  }
}

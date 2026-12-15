package com.carrotsearch.gradle.buildinfra.googlejavaformat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.StreamSupport;
import javax.inject.Inject;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.FileType;
import org.gradle.api.file.ProjectLayout;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.Classpath;
import org.gradle.api.tasks.IgnoreEmptyDirectories;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputFile;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.Optional;
import org.gradle.api.tasks.OutputFile;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;
import org.gradle.internal.logging.text.StyledTextOutput.Style;
import org.gradle.internal.logging.text.StyledTextOutputFactory;
import org.gradle.work.ChangeType;
import org.gradle.work.DisableCachingByDefault;
import org.gradle.work.FileChange;
import org.gradle.work.Incremental;
import org.gradle.work.InputChanges;
import org.gradle.workers.WorkQueue;
import org.gradle.workers.WorkerExecutor;

/**
 * Applies google-java-format to Java sources or verifies they are formatted ({@link
 * #getCheckOnly()}), displaying a diff of what would change. The formatter runs in a separate
 * worker process: its version is the project's choice and it requires access to JDK's compiler
 * internals.
 *
 * <p>The task is incremental: only sources that changed since its last successful run are
 * processed. In addition, the states (size, modification time) of files known to be formatted are
 * stored in {@link #getFileStateCache()}, which tasks can share: sources just formatted by one task
 * are not processed again by another (or by the same task in the next run).
 */
@DisableCachingByDefault(because = "Not worth caching")
public abstract class GoogleJavaFormatTask extends DefaultTask {
  private static final int BATCH_SIZE = 100;

  /** google-java-format needs these, see its documentation. */
  static final List<String> JDK_COMPILER_EXPORTS =
      List.of("api", "code", "file", "main", "model", "parser", "processing", "tree", "util");

  @Incremental
  @InputFiles
  @IgnoreEmptyDirectories
  @PathSensitive(PathSensitivity.RELATIVE)
  public abstract ConfigurableFileCollection getSourceFiles();

  /** The classpath of google-java-format. */
  @Classpath
  public abstract ConfigurableFileCollection getFormatterClasspath();

  /**
   * The formatter's version (or any other identifier). A change invalidates all stored file states.
   */
  @Input
  public abstract Property<String> getFormatterVersion();

  /** The license header each source file should start with (optional). */
  @InputFile
  @Optional
  @PathSensitive(PathSensitivity.NONE)
  public abstract RegularFileProperty getLicenseHeaderFile();

  /** If true, wildcard imports are accepted. Otherwise (the default) they fail the task. */
  @Input
  public abstract Property<Boolean> getAllowWildcardImports();

  /** If true, sources are only verified and the task fails if any of them would change. */
  @Input
  public abstract Property<Boolean> getCheckOnly();

  /** Use colors in the diff of changes. */
  @Internal
  public abstract Property<Boolean> getColorizedOutput();

  /** The limit on the size of the displayed diff of changes (characters). */
  @Internal
  public abstract Property<Integer> getOutputLimit();

  /** The list of files processed in the last run. */
  @OutputFile
  public abstract RegularFileProperty getReportFile();

  /** The states of files known to be formatted (optional). */
  @Internal
  public abstract RegularFileProperty getFileStateCache();

  @Inject
  protected abstract WorkerExecutor getWorkerExecutor();

  @Inject
  protected abstract StyledTextOutputFactory getStyledOutput();

  private final Path projectDir;

  @Inject
  public GoogleJavaFormatTask(ProjectLayout layout) {
    this.projectDir = layout.getProjectDirectory().getAsFile().toPath();
    getCheckOnly().convention(false);
    getAllowWildcardImports().convention(false);
    getColorizedOutput().convention(true);
    getOutputLimit().convention(1024 * 1024 * 2);
    getReportFile().convention(layout.getBuildDirectory().file("gjf/" + getName() + ".txt"));
  }

  @TaskAction
  public void run(InputChanges inputChanges) throws IOException {
    List<File> sourceFiles =
        StreamSupport.stream(inputChanges.getFileChanges(getSourceFiles()).spliterator(), false)
            .filter(
                change ->
                    change.getFileType() == FileType.FILE
                        && change.getChangeType() != ChangeType.REMOVED)
            .map(FileChange::getFile)
            .sorted()
            .toList();

    String licenseHeader = readLicenseHeader();
    boolean allowWildcardImports = getAllowWildcardImports().get();
    String stateKey =
        getFormatterVersion().get()
            + ", header: "
            + licenseHeader.hashCode()
            + (allowWildcardImports ? ", wildcard imports allowed" : "");

    var fileStates = readFileStates(stateKey);
    sourceFiles = removeKnownFormatted(fileStates, sourceFiles);

    boolean checkOnly = getCheckOnly().get();
    getLogger()
        .info(
            "{} {} source file(s) in this run.",
            checkOnly ? "Checking the formatting of" : "Formatting",
            sourceFiles.size());

    if (!sourceFiles.isEmpty()) {
      processSources(sourceFiles, checkOnly, licenseHeader, allowWildcardImports);

      for (File file : sourceFiles) {
        fileStates.put(relativePath(file.getPath()), FileState.of(file.toPath()));
      }
      writeFileStates(stateKey, fileStates);
    }

    List<String> processed = sourceFiles.stream().map(f -> relativePath(f.getPath())).toList();
    Files.writeString(getReportFile().get().getAsFile().toPath(), String.join("\n", processed));
  }

  private void processSources(
      List<File> sourceFiles, boolean checkOnly, String licenseHeader, boolean allowWildcardImports)
      throws IOException {
    WorkQueue workQueue =
        getWorkerExecutor()
            .processIsolation(
                spec -> {
                  spec.getClasspath().from(getFormatterClasspath());
                  spec.forkOptions(
                      options -> {
                        for (String pkg : JDK_COMPILER_EXPORTS) {
                          options.jvmArgs(
                              "--add-exports=jdk.compiler/com.sun.tools.javac."
                                  + pkg
                                  + "=ALL-UNNAMED");
                        }
                      });
                });

    List<File> resultFiles = new ArrayList<>();
    for (int from = 0; from < sourceFiles.size(); from += BATCH_SIZE) {
      List<File> batch = sourceFiles.subList(from, Math.min(sourceFiles.size(), from + BATCH_SIZE));
      File resultFile = new File(getTemporaryDir(), "batch-" + resultFiles.size() + ".bin");
      resultFiles.add(resultFile);
      workQueue.submit(
          GoogleJavaFormatWorkAction.class,
          params -> {
            params.getSourceFiles().setFrom(batch);
            params.getCheckOnly().set(checkOnly);
            params.getLicenseHeader().set(licenseHeader);
            params.getAllowWildcardImports().set(allowWildcardImports);
            params.getResultFile().set(resultFile);
          });
    }
    workQueue.await();

    // path -> diff
    Map<String, String> changed = new LinkedHashMap<>();
    List<String> errors = new ArrayList<>();
    for (File resultFile : resultFiles) {
      try (var in = new DataInputStream(Files.newInputStream(resultFile.toPath()))) {
        while (true) {
          String kind;
          try {
            kind = in.readUTF();
          } catch (EOFException e) {
            break;
          }
          String path = relativePath(in.readUTF());
          String message = new String(in.readNBytes(in.readInt()), StandardCharsets.UTF_8);
          if (kind.equals(GoogleJavaFormatWorkAction.KIND_ERROR)) {
            errors.add(path + ": " + message);
          } else {
            changed.put(path, message);
          }
        }
      }
      Files.delete(resultFile.toPath());
    }

    if (!errors.isEmpty()) {
      throw new GradleException(
          "google-java-format could not process "
              + errors.size()
              + " source file(s):\n  - "
              + String.join("\n  - ", errors));
    }

    if (checkOnly && !changed.isEmpty()) {
      String errorMsg =
          changed.size()
              + " java file(s) have google-java-format violations (run the 'tidy' task to fix).";
      printChanges(changed, errorMsg);
      throw new GradleException(errorMsg);
    }

    if (!checkOnly) {
      getLogger().info("Reformatted {} source file(s).", changed.size());
    }
  }

  private void printChanges(Map<String, String> changed, String errorMsg) {
    boolean colorized = getColorizedOutput().getOrElse(false);
    var out = colorized ? getStyledOutput().create(getClass()) : null;
    StringBuilder plain = new StringBuilder();

    if (colorized) {
      out.withStyle(Style.Failure).append(errorMsg).append(" An overview diff of changes:\n");
    }

    int limit = getOutputLimit().get();
    int written = 0;
    for (var e : changed.entrySet()) {
      if (written > limit) {
        if (colorized) {
          out.append("\n(...and more, omitted)");
        } else {
          plain.append("\n(...and more, omitted)");
        }
        break;
      }

      String diff = "== " + e.getKey() + "\n" + e.getValue() + "\n";
      written += diff.length();

      if (!colorized) {
        plain.append(diff).append("\n");
        continue;
      }

      for (String line : diff.split("\n", -1)) {
        Style style;
        if (line.startsWith("@@") || line.startsWith("==")) {
          style = Style.Description;
        } else if (line.startsWith("-")) {
          style = Style.Failure;
        } else if (line.startsWith("+")) {
          style = Style.Success;
        } else {
          style = Style.Normal;
        }
        out.style(style).append(line).append("\n");
      }
    }

    if (colorized) {
      out.println();
    } else {
      getLogger().error(errorMsg + " An overview diff of changes:\n" + plain);
    }
  }

  private TreeMap<String, FileState> readFileStates(String stateKey) {
    var states = new TreeMap<String, FileState>();
    if (getFileStateCache().isPresent()) {
      Path path = getFileStateCache().get().getAsFile().toPath();
      if (Files.exists(path)) {
        try {
          JsonNode root = new ObjectMapper().readTree(path.toFile());
          // Ignore all stored file states if the formatter (or the license header) changed.
          if (stateKey.equals(root.path("formatter").asText())) {
            for (var e : root.path("files").properties()) {
              states.put(
                  e.getKey(),
                  new FileState(
                      e.getValue().get("size").asLong(), e.getValue().get("lastUpdate").asLong()));
            }
          }
        } catch (Exception e) {
          getLogger().warn("Could not read file states: {}, ignoring it.", path);
          states.clear();
        }
      }
    }
    return states;
  }

  private void writeFileStates(String stateKey, TreeMap<String, FileState> fileStates)
      throws IOException {
    if (getFileStateCache().isPresent()) {
      Map<String, Object> files = new TreeMap<>();
      fileStates.forEach(
          (path, state) ->
              files.put(path, Map.of("size", state.size(), "lastUpdate", state.lastUpdate())));

      Map<String, Object> root = new LinkedHashMap<>();
      root.put("formatter", stateKey);
      root.put("files", files);

      Path path = getFileStateCache().get().getAsFile().toPath();
      Files.createDirectories(path.getParent());
      new ObjectMapper().writerWithDefaultPrettyPrinter().writeValue(path.toFile(), root);
    }
  }

  private List<File> removeKnownFormatted(
      TreeMap<String, FileState> fileStates, List<File> sourceFiles) throws IOException {
    if (fileStates.isEmpty()) {
      return sourceFiles;
    }

    List<File> filtered = new ArrayList<>();
    for (File file : sourceFiles) {
      FileState state = fileStates.get(relativePath(file.getPath()));
      if (state == null || !state.equals(FileState.of(file.toPath()))) {
        filtered.add(file);
      }
    }

    if (filtered.size() != sourceFiles.size()) {
      getLogger()
          .info(
              "Reduced the number of files to process from {} to {} based on stored file states.",
              sourceFiles.size(),
              filtered.size());
    }
    return filtered;
  }

  private String readLicenseHeader() throws IOException {
    if (!getLicenseHeaderFile().isPresent()) {
      return "";
    }
    String header =
        Files.readString(getLicenseHeaderFile().get().getAsFile().toPath())
            .replace("\r\n", "\n")
            .replace("\r", "");
    if (header.isBlank()) {
      return "";
    }
    return header.endsWith("\n") ? header : header + "\n";
  }

  private String relativePath(String file) {
    Path path = Path.of(file);
    return (path.startsWith(projectDir) ? projectDir.relativize(path) : path)
        .toString()
        .replace(File.separatorChar, '/');
  }
}

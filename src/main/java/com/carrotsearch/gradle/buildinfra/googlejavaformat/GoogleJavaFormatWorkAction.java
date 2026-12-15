package com.carrotsearch.gradle.buildinfra.googlejavaformat;

import com.google.googlejavaformat.java.Formatter;
import com.google.googlejavaformat.java.FormatterException;
import com.google.googlejavaformat.java.ImportOrderer;
import com.google.googlejavaformat.java.JavaFormatterOptions;
import com.google.googlejavaformat.java.RemoveUnusedImports;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.eclipse.jgit.diff.DiffFormatter;
import org.eclipse.jgit.diff.EditList;
import org.eclipse.jgit.diff.MyersDiff;
import org.eclipse.jgit.diff.RawText;
import org.eclipse.jgit.diff.RawTextComparator;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.Property;
import org.gradle.workers.WorkAction;
import org.gradle.workers.WorkParameters;

/**
 * Formats a batch of files. Runs in a worker process, with google-java-format on its classpath.
 * Files that changed (or would change) and files that could not be processed are written to the
 * result file.
 */
public abstract class GoogleJavaFormatWorkAction
    implements WorkAction<GoogleJavaFormatWorkAction.Parameters> {
  static final String KIND_CHANGED = "changed";
  static final String KIND_ERROR = "error";

  private static final Pattern WILDCARD_IMPORT =
      Pattern.compile("^import\\s+(?:static\\s+)?[^*\\s]+\\.\\*;", Pattern.MULTILINE);

  public interface Parameters extends WorkParameters {
    ConfigurableFileCollection getSourceFiles();

    Property<Boolean> getCheckOnly();

    /** Empty if there is no license header. */
    Property<String> getLicenseHeader();

    Property<Boolean> getAllowWildcardImports();

    RegularFileProperty getResultFile();
  }

  @Override
  public void execute() {
    var params = getParameters();
    boolean checkOnly = params.getCheckOnly().get();
    String licenseHeader = params.getLicenseHeader().get();
    boolean allowWildcardImports = params.getAllowWildcardImports().get();

    Formatter formatter =
        new Formatter(
            JavaFormatterOptions.builder()
                .style(JavaFormatterOptions.Style.GOOGLE)
                .formatJavadoc(true)
                .build());

    Path resultFile = params.getResultFile().get().getAsFile().toPath();
    try (var out = new DataOutputStream(Files.newOutputStream(resultFile))) {
      for (File file : params.getSourceFiles().getFiles()) {
        Path path = file.toPath();
        try {
          String raw = Files.readString(path);
          boolean crlf = raw.contains("\r\n");
          String input = raw.replace("\r\n", "\n").replace("\r", "");
          String output = format(formatter, input, licenseHeader, allowWildcardImports);

          // Line endings are left as they are (they may be a matter of git configuration).
          if (!input.equals(output)) {
            if (!checkOnly) {
              Files.writeString(path, crlf ? output.replace("\n", "\r\n") : output);
            }
            record(out, KIND_CHANGED, file, checkOnly ? diff(input, output) : "");
          }
        } catch (FormatterException | IOException | RuntimeException e) {
          record(out, KIND_ERROR, file, String.valueOf(e.getMessage()));
        }
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static void record(DataOutputStream out, String kind, File file, String message)
      throws IOException {
    out.writeUTF(kind);
    out.writeUTF(file.getPath());
    byte[] bytes = message.getBytes(StandardCharsets.UTF_8);
    out.writeInt(bytes.length);
    out.write(bytes);
  }

  static String format(
      Formatter formatter, String input, String licenseHeader, boolean allowWildcardImports)
      throws FormatterException {
    if (!input.isEmpty() && !input.endsWith("\n")) {
      input = input + "\n";
    }

    Matcher matcher = WILDCARD_IMPORT.matcher(input);
    if (!allowWildcardImports && matcher.find()) {
      throw new IllegalArgumentException(
          "replace wildcard imports with explicit imports (this can't be fixed automatically;"
              + " googleJavaFormat { allowWildcardImports = true } accepts them): "
              + matcher.group());
    }

    String output = ImportOrderer.reorderImports(input, JavaFormatterOptions.Style.GOOGLE);
    output = RemoveUnusedImports.removeUnusedImports(output);
    output = formatter.formatSource(output);
    return applyLicenseHeader(output, licenseHeader);
  }

  /**
   * Ensures the source starts with the given header. An existing leading block comment (other than
   * javadoc) is assumed to be a previous header and is replaced.
   */
  static String applyLicenseHeader(String source, String header) {
    if (header.isEmpty() || source.startsWith(header)) {
      return source;
    }

    String rest = source.stripLeading();
    if (rest.startsWith("/*") && !rest.startsWith("/**")) {
      int end = rest.indexOf("*/");
      if (end >= 0) {
        rest = rest.substring(end + 2).stripLeading();
      }
    }
    return header + rest;
  }

  /**
   * Returns a git-style diff between the two strings (unix line endings), with whitespace made
   * visible. Borrowed from spotless (DiffMessageFormatter), via Apache Lucene.
   */
  static String diff(String dirty, String clean) throws IOException {
    RawText a = new RawText(visibleWhitespace(dirty).getBytes(StandardCharsets.UTF_8));
    RawText b = new RawText(visibleWhitespace(clean).getBytes(StandardCharsets.UTF_8));
    EditList edits = new EditList();
    edits.addAll(MyersDiff.INSTANCE.diff(RawTextComparator.DEFAULT, a, b));

    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (DiffFormatter formatter = new DiffFormatter(out)) {
      formatter.format(edits, a, b);
    }

    // Newlines are displayed explicitly.
    return out.toString(StandardCharsets.UTF_8)
        .replace("\\ No newline at end of file\n", "")
        .stripTrailing();
  }

  private static String visibleWhitespace(String input) {
    return input.replace(' ', '\u00b7').replace("\t", "\\t");
  }
}

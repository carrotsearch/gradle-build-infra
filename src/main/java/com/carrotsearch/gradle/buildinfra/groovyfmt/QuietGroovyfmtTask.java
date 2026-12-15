package com.carrotsearch.gradle.buildinfra.groovyfmt;

import io.github.costajohnt.groovyfmt.GroovyfmtTask;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import javax.inject.Inject;
import org.gradle.api.Action;
import org.gradle.api.tasks.UntrackedTask;
import org.gradle.process.ExecOperations;
import org.gradle.process.ExecResult;
import org.gradle.process.ExecSpec;
import org.gradle.process.JavaExecSpec;

/**
 * A groovyfmt task that only speaks up when there is something to report. The output of groovyfmt
 * (both streams) is collected and:
 *
 * <ul>
 *   <li>if groovyfmt fails, logged as an error, in one piece (right next to the failure),
 *   <li>otherwise logged without summary lines that report nothing ("0 violations in 5 files").
 * </ul>
 */
@UntrackedTask(because = "groovyfmt processes files in place")
public abstract class QuietGroovyfmtTask extends GroovyfmtTask {
  /** Summaries of runs that found (or changed) nothing. */
  private static final Pattern NOTHING_TO_REPORT =
      Pattern.compile(
          "fixed 0 violations in 0 files"
              + "|0 violations in \\d+ files?"
              + "|reformatted 0 of \\d+ files?"
              + "|would reformat 0 of \\d+ files?");

  @Inject
  protected abstract ExecOperations getDelegateExecOperations();

  @Override
  protected ExecOperations getExecOperations() {
    ExecOperations delegate = getDelegateExecOperations();
    return new ExecOperations() {
      @Override
      public ExecResult exec(Action<? super ExecSpec> action) {
        var output = new ByteArrayOutputStream();
        ExecResult result =
            delegate.exec(
                spec -> {
                  action.execute(spec);
                  spec.setStandardOutput(output);
                  spec.setErrorOutput(output);
                });
        report(output.toString(StandardCharsets.UTF_8), result.getExitValue() == 0);
        return result;
      }

      @Override
      public ExecResult javaexec(Action<? super JavaExecSpec> action) {
        return delegate.javaexec(action);
      }
    };
  }

  private void report(String output, boolean success) {
    if (!success) {
      if (!output.isBlank()) {
        getLogger().error(output.stripTrailing());
      }
      return;
    }

    String remaining =
        output
            .lines()
            .filter(line -> !NOTHING_TO_REPORT.matcher(line.strip()).matches())
            .collect(Collectors.joining("\n"));
    if (!remaining.isBlank()) {
      getLogger().lifecycle(remaining.stripTrailing());
    }
  }
}

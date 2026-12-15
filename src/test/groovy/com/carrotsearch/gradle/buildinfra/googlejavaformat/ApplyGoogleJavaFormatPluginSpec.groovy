package com.carrotsearch.gradle.buildinfra.googlejavaformat

import com.carrotsearch.gradle.buildinfra.AbstractIntegTest
import org.gradle.testkit.runner.TaskOutcome

class ApplyGoogleJavaFormatPluginSpec extends AbstractIntegTest {
  static final String HEADER = "/*\n * The header.\n */\n"

  static final String FORMATTED = """\
    package com.example;

    import java.util.List;

    /** Foo. */
    public class Foo {
      List<String> list;
    }
    """.stripIndent()

  void fixture() {
    rootPluginFixture()
    file("build-options.properties", """
      buildinfra.groovyfmt=false
      buildinfra.dependencyChecks=false
    """)
    buildFile("""
      plugins {
        id 'java'
        id 'com.carrotsearch.gradle.buildinfra'
      }

      repositories {
        mavenCentral()
      }
    """)
  }

  File javaFile(String name, String text) {
    def f = new File(testProjectDir, "src/main/java/com/example/${name}.java")
    f.parentFile.mkdirs()
    f.setText(text, "UTF-8")
    return f
  }

  def "java sources are checked and formatted"() {
    given:
    fixture()
    def foo = javaFile("Foo", "package com.example;\n"
        + "import java.util.Map;\nimport java.util.List;\n"
        + "/** Foo. */\npublic class Foo { List<String>   list; }")
    def crlf = javaFile("Crlf", "package com.example;\r\n\r\n/** Crlf. */\r\npublic class Crlf {\r\n int a;\r\n}\r\n")
    def generated = new File(testProjectDir, "build/generated/Gen.java")
    generated.parentFile.mkdirs()
    generated.setText("class   Gen {}", "UTF-8")

    when:
    def check = gradleRunner("check").buildAndFail()

    then:
    check.task(":checkGoogleJavaFormat").outcome == TaskOutcome.FAILED
    check.output.contains("2 java file(s) have google-java-format violations (run the 'tidy' task to fix).")
    containsLines(check.output, """
      == src/main/java/com/example/Foo.java
      @@ -1,5 +1,8 @@
      package\u00b7com.example;
      -import\u00b7java.util.Map;
      +
      import\u00b7java.util.List;
      +
    """)
    foo.getText("UTF-8").contains("java.util.Map")

    when:
    def tidy = gradleRunner("tidy", "check", "--info").build()

    then:
    tidy.task(":applyGoogleJavaFormat").outcome == TaskOutcome.SUCCESS
    tidy.task(":checkGoogleJavaFormat").outcome == TaskOutcome.SUCCESS
    foo.getText("UTF-8") == FORMATTED
    // Line endings are preserved.
    crlf.getText("UTF-8") == "package com.example;\r\n\r\n/** Crlf. */\r\npublic class Crlf {\r\n  int a;\r\n}\r\n"

    // The check after tidy skipped everything tidy has just formatted.
    containsLines(tidy.output, "Checking the formatting of 0 source file(s) in this run.")

    when: "sources rewritten by the previous run are known to be formatted"
    def again = gradleRunner("tidy", "check", "--info").build()

    then:
    containsLines(again.output, "Formatting 0 source file(s) in this run.")
    again.task(":checkGoogleJavaFormat").outcome == TaskOutcome.UP_TO_DATE

    when:
    def upToDate = gradleRunner("tidy", "check").build()

    then:
    upToDate.task(":applyGoogleJavaFormat").outcome == TaskOutcome.UP_TO_DATE
  }

  def "license headers are applied and exclusions respected"() {
    given:
    fixture()
    file("gradle/spotless/license-header.txt", HEADER)
    new File(testProjectDir, "build.gradle") << """
      sourceSets.main.java.srcDir "src/main/templates"

      googleJavaFormat {
        exclude "src/main/templates/**"
      }
    """.stripIndent()
    def foo = javaFile("Foo", FORMATTED)
    def old = javaFile("Old", "/* An old header. */\n\n" + FORMATTED.replace("Foo", "Old"))
    def info = javaFile("package-info", "/** Package docs. */\npackage com.example;\n")
    def template = new File(testProjectDir, "src/main/templates/com/example/Template.java")
    template.parentFile.mkdirs()
    template.setText("package   com.example;  class Template {}", "UTF-8")

    when:
    def check = gradleRunner("checkGoogleJavaFormat").buildAndFail()

    then:
    check.output.contains("3 java file(s) have google-java-format violations")

    when:
    gradleRunner("tidy", "checkGoogleJavaFormat").build()

    then:
    foo.getText("UTF-8") == HEADER + FORMATTED
    old.getText("UTF-8") == HEADER + FORMATTED.replace("Foo", "Old")
    info.getText("UTF-8") == HEADER + "/** Package docs. */\npackage com.example;\n"
    template.getText("UTF-8") == "package   com.example;  class Template {}"
  }

  def "wildcard imports and syntax errors fail the build"() {
    given:
    fixture()
    javaFile("Foo", FORMATTED.replace("java.util.List", "java.util.*"))
    javaFile("Broken", "package com.example;\nclass Broken {\n")

    when:
    def tidy = gradleRunner("tidy").buildAndFail()

    then:
    tidy.task(":applyGoogleJavaFormat").outcome == TaskOutcome.FAILED
    containsLines(tidy.output, "google-java-format could not process 2 source file(s):")
    tidy.output.contains("Foo.java: replace wildcard imports with explicit imports")
    tidy.output.contains("src/main/java/com/example/Broken.java: ")
  }

  def "wildcard imports can be allowed"() {
    given:
    fixture()
    buildFile("""
      plugins {
        id 'java'
        id 'com.carrotsearch.gradle.buildinfra'
      }

      repositories {
        mavenCentral()
      }

      googleJavaFormat {
        allowWildcardImports = true
      }
    """)
    def source = FORMATTED.replace("java.util.List", "java.util.*")
    def foo = javaFile("Foo", source)

    when:
    def check = gradleRunner("check").build()

    then:
    check.task(":checkGoogleJavaFormat").outcome == TaskOutcome.SUCCESS
    foo.getText("UTF-8") == source
  }
}

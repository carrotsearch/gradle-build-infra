package com.carrotsearch.gradle.buildinfra.groovyfmt

import com.carrotsearch.gradle.buildinfra.AbstractIntegTest
import org.gradle.testkit.runner.TaskOutcome
import spock.lang.Requires

/** These tests download the groovyfmt binary (from GitHub releases). */
@Requires({
  ApplyGroovyfmtPlugin.isSupportedPlatform(System.getProperty("os.name"), System.getProperty("os.arch"))
})
class ApplyGroovyfmtPluginSpec extends AbstractIntegTest {
  static final String UNFORMATTED = "plugins {\n        id 'base'\n}\n"

  void fixture() {
    rootPluginFixture()
    settingsFile("""
      rootProject.name = 'test'
      include 'sub'
    """)
    buildFile("""
      plugins {
        id 'com.carrotsearch.gradle.buildinfra'
      }
    """)
    new File(testProjectDir, "sub").mkdirs()
    new File(testProjectDir, "sub/build.gradle").setText(UNFORMATTED, "UTF-8")
    // Only gradle scripts are covered.
    file("sub/src/main/groovy/Foo.groovy", "class Foo {\n        int a\n}\n")
  }

  def "gradle scripts are checked and formatted with a two-space indent by default"() {
    given:
    fixture()
    def groovySource = new File(testProjectDir, "sub/src/main/groovy/Foo.groovy")
    def groovySourceText = groovySource.getText("UTF-8")

    when:
    def check = gradleRunner("groovyfmtCheck").buildAndFail()

    then:
    check.task(":groovyfmtCheck").outcome == TaskOutcome.FAILED
    check.output.contains("build.gradle")
    check.output.contains("would reformat 1 of 3 files")
    !check.output.contains("Foo.groovy")

    when:
    def tidy = gradleRunner("tidy", "groovyfmtCheck", "groovyfmtLint").build()

    then:
    tidy.task(":groovyfmtLintFix").outcome == TaskOutcome.SUCCESS
    tidy.task(":groovyfmtFormat").outcome == TaskOutcome.SUCCESS
    tidy.task(":groovyfmtCheck").outcome == TaskOutcome.SUCCESS
    tidy.output.contains("reformatted 1 of 3 files")
    // Nothing is printed if there is nothing to report.
    !tidy.output.contains("would reformat")
    !tidy.output.contains("0 violations")
    new File(testProjectDir, "sub/build.gradle").getText("UTF-8") == "plugins {\n  id 'base'\n}\n"
    groovySource.getText("UTF-8") == groovySourceText
  }

  def "the project's groovyfmt configuration takes precedence"() {
    given:
    fixture()
    file(".groovyfmt.toml", "indent = 3")

    when:
    gradleRunner("tidy").build()

    then:
    new File(testProjectDir, "sub/build.gradle").getText("UTF-8") == "plugins {\n   id 'base'\n}\n"
  }
}

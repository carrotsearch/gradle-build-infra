package com.carrotsearch.gradle.buildinfra.googlejavaformat;

import java.util.List;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.Property;

/** Per-project configuration of google-java-format tasks ({@code googleJavaFormat { }}). */
public abstract class GoogleJavaFormatExtension {
  public static final String NAME = "googleJavaFormat";

  /**
   * The license header each Java source should start with. Default: {@code
   * gradle/spotless/license-header.txt} of the root project, if it exists.
   */
  public abstract RegularFileProperty getLicenseHeaderFile();

  /** Ant-style patterns of files to skip, relative to the project's directory. */
  public abstract ListProperty<String> getExcludes();

  /**
   * If true, wildcard imports are accepted (and left as they are). Default: false, wildcard imports
   * fail the build.
   */
  public abstract Property<Boolean> getAllowWildcardImports();

  public void exclude(String... patterns) {
    getExcludes().addAll(List.of(patterns));
  }
}

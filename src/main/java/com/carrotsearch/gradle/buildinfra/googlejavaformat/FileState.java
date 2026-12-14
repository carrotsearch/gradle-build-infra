package com.carrotsearch.gradle.buildinfra.googlejavaformat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** The state of a source file known to be formatted. */
record FileState(long size, long lastUpdate) {
  static FileState of(Path path) throws IOException {
    return new FileState(Files.size(path), Files.getLastModifiedTime(path).toMillis());
  }
}

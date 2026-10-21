package com.example.solr.reindex;

import java.nio.file.Path;
import java.util.regex.Pattern;
import org.apache.lucene.index.IndexFileNames;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;

final class Names {

  private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9._-]{0,127}");
  private static final Pattern HANDLER = Pattern.compile("/[A-Za-z0-9_-]+(/[A-Za-z0-9_-]+)*");
  private static final Pattern INDEX = Pattern.compile("index(\\.[0-9]{1,20})?");
  private static final Pattern BUILD = Pattern.compile("reindex-build\\.[0-9]{1,20}");
  private static final Pattern INDEX_FILE =
      Pattern.compile("segments_[0-9a-z]+|" + IndexFileNames.CODEC_FILE_PATTERN.pattern());

  private Names() {}

  static String requireToken(String value, String what) {
    return require(value, TOKEN, what);
  }

  static String requireHandlerPath(String value) {
    return require(value, HANDLER, "handler path");
  }

  static String requireIndexDirectory(String value) {
    return require(value, INDEX, "index directory");
  }

  static String requireBuildDirectory(String value) {
    return require(value, BUILD, "build directory");
  }

  static String installedName(String build) {
    return "index" + requireBuildDirectory(build).substring(build.indexOf('.'));
  }

  static Path resolveIndexFile(Path directory, String file) {
    if (file == null || file.indexOf('/') >= 0 || file.indexOf('\\') >= 0) {
      throw new SolrException(ErrorCode.BAD_REQUEST, "Invalid index file name: " + file);
    }
    require(file, INDEX_FILE, "index file name");
    Path resolved = directory.resolve(file).normalize();
    if (!directory.normalize().equals(resolved.getParent())) {
      throw new SolrException(ErrorCode.BAD_REQUEST, "Index file escapes its directory: " + file);
    }
    return resolved;
  }

  private static String require(String value, Pattern pattern, String what) {
    if (value == null || !pattern.matcher(value).matches() || value.contains("..")) {
      throw new SolrException(ErrorCode.BAD_REQUEST, "Invalid " + what + ": " + value);
    }
    return value;
  }
}

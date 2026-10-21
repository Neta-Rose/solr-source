package com.example.solr.reindex;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.apache.solr.common.SolrException;
import org.apache.solr.common.SolrException.ErrorCode;
import org.apache.solr.common.util.NamedList;

final class SourceRegistry {

  static final String SOURCES = "sources";
  static final String ALLOW_AD_HOC = "allowAdHocSources";

  private final Map<String, Configured> sources;
  private final boolean allowAdHoc;

  private SourceRegistry(Map<String, Configured> sources, boolean allowAdHoc) {
    this.sources = Map.copyOf(sources);
    this.allowAdHoc = allowAdHoc;
  }

  static SourceRegistry empty() {
    return new SourceRegistry(Map.of(), false);
  }

  static SourceRegistry from(NamedList<?> args) {
    Map<String, Configured> sources = new LinkedHashMap<>();
    if (args.get(SOURCES) instanceof NamedList<?> configured) {
      configured.forEach(
          (name, value) -> {
            Names.requireToken(name, "source name");
            if (!(value instanceof NamedList<?> entry) || entry.get("zkHost") == null) {
              throw new SolrException(
                  ErrorCode.SERVER_ERROR, "Reindex source '" + name + "' needs a zkHost");
            }
            sources.put(
                name,
                new Configured(
                    entry.get("zkHost").toString(),
                    Optional.ofNullable(entry.get("user")).map(Object::toString),
                    password(name, entry)));
          });
    }
    return new SourceRegistry(
        sources, Boolean.parseBoolean(String.valueOf(args.get(ALLOW_AD_HOC))));
  }

  private static Optional<Secret> password(String name, NamedList<?> entry) {
    Optional<String> literal = Optional.ofNullable(entry.get("password")).map(Object::toString);
    Optional<String> variable = Optional.ofNullable(entry.get("passwordEnv")).map(Object::toString);
    if (literal.isPresent() && variable.isPresent()) {
      throw new SolrException(
          ErrorCode.SERVER_ERROR,
          "Reindex source '" + name + "' sets both password and passwordEnv");
    }
    return variable
        .map(
            env ->
                Optional.ofNullable(System.getenv(env))
                    .orElseThrow(
                        () ->
                            new SolrException(
                                ErrorCode.SERVER_ERROR,
                                "Environment variable "
                                    + env
                                    + " for reindex source '"
                                    + name
                                    + "' is not set")))
        .or(() -> literal)
        .map(Secret::new);
  }

  SourceSpec resolve(
      Optional<String> name, Optional<String> zkHost, String collection, String handler) {
    Names.requireToken(collection, "source collection");
    Names.requireHandlerPath(handler);
    if (name.isPresent()) {
      Configured configured = sources.get(name.get());
      if (configured == null) {
        throw new SolrException(
            ErrorCode.BAD_REQUEST, "Unknown reindex source '" + name.get() + "'");
      }
      if (zkHost.isPresent() && !zkHost.get().equals(configured.zkHost())) {
        throw new SolrException(
            ErrorCode.BAD_REQUEST, "source.zkHost does not match source '" + name.get() + "'");
      }
      return new SourceSpec(
          name,
          Optional.of(configured.zkHost()),
          collection,
          configured.user(),
          configured.password(),
          handler);
    }
    if (zkHost.isPresent() && !allowAdHoc) {
      throw new SolrException(
          ErrorCode.FORBIDDEN,
          "Ad hoc source.zkHost is disabled; configure a named source or set " + ALLOW_AD_HOC);
    }
    return new SourceSpec(
        Optional.empty(), zkHost, collection, Optional.empty(), Optional.empty(), handler);
  }

  private record Configured(String zkHost, Optional<String> user, Optional<Secret> password) {}
}

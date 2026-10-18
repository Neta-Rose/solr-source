package com.example.solr.clausestats;

import java.util.List;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import org.apache.solr.common.SolrException;

/**
 * Validates {@code {!tap}} tags and matches them against {@code clauseStats.tags}: {@code tag}
 * (exact), {@code group.*} (children only), {@code group.**} (group and children) and {@code *}.
 */
public final class TagSelector {

  public static final TagSelector ALL = new TagSelector(List.of(tag -> true));

  private static final Pattern VALID_TAG = Pattern.compile("[A-Za-z0-9_.\\-]{1,128}");
  private static final Pattern COMMA = Pattern.compile(",");
  private static final String SUBTREE = ".**";
  private static final String CHILDREN = ".*";

  private final List<Predicate<String>> patterns;

  private TagSelector(List<Predicate<String>> patterns) {
    this.patterns = patterns;
  }

  public static String validate(String tag) {
    if (tag == null || tag.isEmpty()) {
      throw badRequest("{!tap} requires a 'tag' local param");
    }
    if (!VALID_TAG.matcher(tag).matches()) {
      throw badRequest("{!tap} tag must match " + VALID_TAG.pattern() + ", got: " + tag);
    }
    return tag;
  }

  public static TagSelector parse(String csv) {
    if (csv == null || csv.isBlank()) {
      return ALL;
    }
    List<String> entries =
        COMMA.splitAsStream(csv).map(String::strip).filter(entry -> !entry.isEmpty()).toList();
    if (entries.isEmpty() || entries.contains("*")) {
      return ALL;
    }
    return new TagSelector(entries.stream().map(TagSelector::pattern).toList());
  }

  public boolean selects(String tag) {
    return patterns.stream().anyMatch(pattern -> pattern.test(tag));
  }

  private static Predicate<String> pattern(String entry) {
    if (entry.endsWith(SUBTREE)) {
      String root = validate(entry.substring(0, entry.length() - SUBTREE.length()));
      return tag -> tag.equals(root) || isDescendant(tag, root);
    }
    if (entry.endsWith(CHILDREN)) {
      String parent = validate(entry.substring(0, entry.length() - CHILDREN.length()));
      return tag -> isDescendant(tag, parent);
    }
    String exact = validate(entry);
    return exact::equals;
  }

  private static boolean isDescendant(String tag, String ancestor) {
    return tag.length() > ancestor.length() + 1
        && tag.startsWith(ancestor)
        && tag.charAt(ancestor.length()) == '.';
  }

  private static SolrException badRequest(String message) {
    return new SolrException(SolrException.ErrorCode.BAD_REQUEST, message);
  }
}

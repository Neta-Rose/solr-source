package com.example.solr.clausestats;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import org.apache.solr.common.SolrException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class TagSelectorTest {

  @Provide
  Arbitrary<String> segments() {
    return Arbitraries.strings()
        .withCharRange('a', 'z')
        .numeric()
        .withChars('_', '-')
        .ofMinLength(1)
        .ofMaxLength(12);
  }

  @Property
  void everythingSelectsEveryTag(@ForAll("segments") String tag) {
    assertThat(TagSelector.parse("*").selects(tag)).isTrue();
    assertThat(TagSelector.parse(null).selects(tag)).isTrue();
  }

  @Property
  void exactSelectsOnlyItself(@ForAll("segments") String tag, @ForAll("segments") String child) {
    TagSelector selector = TagSelector.parse(tag);
    assertThat(selector.selects(tag)).isTrue();
    assertThat(selector.selects(tag + "." + child)).isFalse();
  }

  @Property
  void childrenExcludeTheGroupItself(
      @ForAll("segments") String group, @ForAll("segments") String child) {
    TagSelector selector = TagSelector.parse(group + ".*");
    assertThat(selector.selects(group)).isFalse();
    assertThat(selector.selects(group + "." + child)).isTrue();
    assertThat(selector.selects(group + child)).isFalse();
  }

  @Property
  void subtreeIncludesTheGroupAndItsDescendants(
      @ForAll("segments") String group, @ForAll("segments") String child) {
    TagSelector selector = TagSelector.parse(group + ".**");
    assertThat(selector.selects(group)).isTrue();
    assertThat(selector.selects(group + "." + child + "." + child)).isTrue();
    assertThat(selector.selects(group + child)).isFalse();
  }

  @Test
  void csvCombinesPatternsIgnoringBlanks() {
    TagSelector selector = TagSelector.parse(" recency , , content.* ");
    assertThat(selector.selects("recency")).isTrue();
    assertThat(selector.selects("content.terms")).isTrue();
    assertThat(selector.selects("content")).isFalse();
  }

  @Test
  void aStarAnywhereSubsumesTheList() {
    assertThat(TagSelector.parse("recency,*")).isSameAs(TagSelector.ALL);
  }

  @ParameterizedTest
  @ValueSource(strings = {"content.phrase", "a", "A_b-c.9"})
  void acceptsLegalTags(String tag) {
    assertThat(TagSelector.validate(tag)).isEqualTo(tag);
  }

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(strings = {"has space", "has/slash", "has:colon"})
  void rejectsIllegalTagsAsBadRequest(String tag) {
    assertThatThrownBy(() -> TagSelector.validate(tag))
        .isInstanceOfSatisfying(SolrException.class, e -> assertThat(e.code()).isEqualTo(400));
  }

  @ParameterizedTest
  @ValueSource(strings = {".*", "bad tag.**", "a/b"})
  void rejectsIllegalPatternsAsBadRequest(String pattern) {
    assertThatThrownBy(() -> TagSelector.parse(pattern)).isInstanceOf(SolrException.class);
  }
}

package com.example.solr.reindex;

import java.util.Arrays;
import org.apache.lucene.index.CodecReader;
import org.apache.lucene.index.FilterMergePolicy;
import org.apache.lucene.index.MergePolicy;

final class PerReaderMergePolicy extends FilterMergePolicy {

  PerReaderMergePolicy(MergePolicy delegate) {
    super(delegate);
  }

  @Override
  public MergeSpecification findMerges(CodecReader... readers) {
    MergeSpecification specification = new MergeSpecification();
    Arrays.stream(readers).map(OneMerge::new).forEach(specification::add);
    return specification;
  }
}

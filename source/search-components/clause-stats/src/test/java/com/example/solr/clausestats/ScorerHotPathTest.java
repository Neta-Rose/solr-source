/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.example.solr.clausestats;

import org.apache.lucene.tests.util.LuceneTestCase;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

/**
 * The per-document path must take no lock and touch no atomic.
 *
 * This is asserted against the <em>compiled</em> {@code score()} rather than by reading the source,
 * because the entire justification for this design over one query facet per clause is that the
 * per-document cost is a compare and a few adds. A synchronized block or a {@code LongAdder} added
 * later would not fail any behavioural test -- it would just quietly cost more than the thing it
 * replaced.
 */
public class ScorerHotPathTest extends LuceneTestCase {

  /** What we found in one method's bytecode. */
  private record Scan(
      boolean monitors, List<String> atomics, List<String> allocations, boolean found) {}

  private static Scan scanScore(Class<?> clazz) throws Exception {
    String resource = clazz.getSimpleName() + ".class";
    boolean[] monitors = {false};
    boolean[] found = {false};
    List<String> atomics = new ArrayList<>();
    List<String> allocations = new ArrayList<>();

    try (InputStream in = clazz.getResourceAsStream(resource)) {
      assertNotNull("cannot read bytecode for " + clazz, in);
      new ClassReader(in)
          .accept(
              new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String sig, String[] ex) {
                  if (!name.equals("score") || !descriptor.equals("()F")) {
                    return null;
                  }
                  found[0] = true;
                  assertFalse(
                      clazz.getSimpleName() + ".score() must not be synchronized",
                      (access & Opcodes.ACC_SYNCHRONIZED) != 0);

                  return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitInsn(int opcode) {
                      if (opcode == Opcodes.MONITORENTER || opcode == Opcodes.MONITOREXIT) {
                        monitors[0] = true;
                      }
                    }

                    @Override
                    public void visitMethodInsn(
                        int op, String owner, String n, String desc, boolean itf) {
                      if (owner.startsWith("java/util/concurrent/atomic")) {
                        atomics.add(owner + "." + n);
                      }
                    }

                    @Override
                    public void visitFieldInsn(int op, String owner, String n, String desc) {
                      if (owner.startsWith("java/util/concurrent/atomic")) {
                        atomics.add(owner + "." + n);
                      }
                    }

                    @Override
                    public void visitTypeInsn(int opcode, String type) {
                      if (opcode == Opcodes.NEW) {
                        allocations.add(type);
                      }
                    }
                  };
                }
              },
              ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
    }
    return new Scan(monitors[0], atomics, allocations, found[0]);
  }

  private void assertHotPathIsClean(Class<?> clazz) throws Exception {
    Scan scan = scanScore(clazz);
    assertTrue("no score()F found in " + clazz, scan.found());
    assertFalse(clazz.getSimpleName() + ".score() contains a monitor", scan.monitors());
    assertEquals(
        clazz.getSimpleName() + ".score() touches java.util.concurrent.atomic: " + scan.atomics(),
        List.of(),
        scan.atomics());
    assertEquals(
        clazz.getSimpleName() + ".score() allocates: " + scan.allocations(),
        List.of(),
        scan.allocations());
  }

  public void testScoringTapScorerHotPathIsClean() throws Exception {
    assertHotPathIsClean(ScoringTapScorer.class);
  }

  public void testCountingTapScorerHotPathIsClean() throws Exception {
    assertHotPathIsClean(CountingTapScorer.class);
  }

  /**
   * The counters themselves must be plain fields.
   *
   * A volatile write per document would reintroduce exactly the memory-barrier cost the design
   * exists to avoid, and the bytecode at the access site cannot reveal volatility -- only the field
   * declaration can.
   */
  public void testLeafAccumFieldsArePlain() {
    for (Field f : LeafAccum.class.getDeclaredFields()) {
      if (f.isSynthetic()) {
        continue;
      }
      int m = f.getModifiers();
      assertFalse("LeafAccum." + f.getName() + " must not be volatile", Modifier.isVolatile(m));
      assertFalse("LeafAccum." + f.getName() + " must not be static", Modifier.isStatic(m));
      assertTrue(
          "LeafAccum." + f.getName() + " must be a primitive counter, not a boxed/atomic type",
          f.getType().isPrimitive());
    }
  }

  /** No synchronized methods anywhere on the scorers, not just on score(). */
  public void testNoSynchronizedMethodsOnScorers() {
    for (Class<?> c :
        List.of(ScoringTapScorer.class, CountingTapScorer.class, TapScorerBase.class)) {
      for (Method m : c.getDeclaredMethods()) {
        assertFalse(
            c.getSimpleName() + "." + m.getName() + " must not be synchronized",
            Modifier.isSynchronized(m.getModifiers()));
      }
    }
  }

  /**
   * Guard against the sampling function regressing into something stateful.
   *
   * If it ever gained an instance, a field, or a lock, per-clause divergence would follow and the
   * shares would silently become noise.
   */
  public void testSamplingIsStateless() {
    for (Field f : Sampling.class.getDeclaredFields()) {
      assertTrue(
          "Sampling." + f.getName() + " must be a static constant",
          Modifier.isStatic(f.getModifiers()) && Modifier.isFinal(f.getModifiers()));
    }
    for (Method m : Sampling.class.getDeclaredMethods()) {
      assertTrue("Sampling." + m.getName() + " must be static", Modifier.isStatic(m.getModifiers()));
      assertFalse(Modifier.isSynchronized(m.getModifiers()));
    }
  }
}

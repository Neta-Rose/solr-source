package com.example.solr.clausestats;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/** The per-document path must take no lock, touch no atomic and allocate nothing. */
class ScorerHotPathTest {

  static Stream<Arguments> hotMethods() {
    return Stream.of(
        Arguments.of(ScoringTapScorer.class, "score", "()F"),
        Arguments.of(CountingTapScorer.class, "score", "()F"),
        Arguments.of(TapScorer.class, "sampled", "(I)Z"),
        Arguments.of(Sampling.class, "selects", "(II)Z"));
  }

  @ParameterizedTest(name = "{0}.{1}")
  @MethodSource("hotMethods")
  void hotMethodIsLockFreeAtomicFreeAndAllocationFree(Class<?> type, String name, String descriptor)
      throws IOException {
    List<String> violations = scan(type, name, descriptor);

    assertThat(violations).isEmpty();
  }

  @Test
  void leafCountersArePlainPrimitiveFields() {
    assertThat(LeafAccumulator.class.getDeclaredFields())
        .filteredOn(field -> !field.isSynthetic())
        .isNotEmpty()
        .allSatisfy(
            field -> {
              assertThat(field.getType().isPrimitive()).as(field.getName()).isTrue();
              assertThat(Modifier.isVolatile(field.getModifiers())).as(field.getName()).isFalse();
              assertThat(Modifier.isStatic(field.getModifiers())).as(field.getName()).isFalse();
            });
  }

  @Test
  void scorersDeclareNoSynchronizedMethods() {
    assertThat(
            Stream.of(TapScorer.class, ScoringTapScorer.class, CountingTapScorer.class)
                .flatMap(type -> Arrays.stream(type.getDeclaredMethods())))
        .noneMatch(method -> Modifier.isSynchronized(method.getModifiers()));
  }

  @Test
  void samplingIsStateless() {
    assertThat(Sampling.class.getDeclaredFields())
        .allMatch(
            field ->
                Modifier.isStatic(field.getModifiers()) && Modifier.isFinal(field.getModifiers()));
    assertThat(Sampling.class.getDeclaredMethods())
        .allMatch(method -> Modifier.isStatic(method.getModifiers()));
  }

  private static List<String> scan(Class<?> type, String name, String descriptor)
      throws IOException {
    List<String> violations = new ArrayList<>();
    boolean[] found = {false};
    try (InputStream bytecode = type.getResourceAsStream(type.getSimpleName() + ".class")) {
      assertThat(bytecode).as("bytecode of %s", type).isNotNull();
      new ClassReader(bytecode)
          .accept(
              new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(
                    int access, String method, String desc, String signature, String[] exceptions) {
                  if (!method.equals(name) || !desc.equals(descriptor)) {
                    return null;
                  }
                  found[0] = true;
                  if ((access & Opcodes.ACC_SYNCHRONIZED) != 0) {
                    violations.add("synchronized method");
                  }
                  return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitInsn(int opcode) {
                      if (opcode == Opcodes.MONITORENTER) {
                        violations.add("monitor");
                      }
                    }

                    @Override
                    public void visitMethodInsn(
                        int opcode, String owner, String called, String desc, boolean itf) {
                      if (owner.startsWith("java/util/concurrent")) {
                        violations.add("call to " + owner + "." + called);
                      }
                    }

                    @Override
                    public void visitTypeInsn(int opcode, String typeName) {
                      if (opcode == Opcodes.NEW) {
                        violations.add("allocation of " + typeName);
                      }
                    }

                    @Override
                    public void visitInvokeDynamicInsn(
                        String called,
                        String desc,
                        org.objectweb.asm.Handle handle,
                        Object... args) {
                      violations.add("invokedynamic " + called);
                    }
                  };
                }
              },
              ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
    }
    assertThat(found[0]).as("%s.%s%s exists", type.getSimpleName(), name, descriptor).isTrue();
    return violations;
  }
}

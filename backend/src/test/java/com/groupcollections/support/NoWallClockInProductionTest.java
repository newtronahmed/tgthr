package com.groupcollections.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * T507: production code reads time from the injected {@code Clock}, never from the wall clock.
 *
 * <p>This is the guard T506 wanted. An integration test with a mutable clock can only prove the
 * seam for the one service it exercises, and it pollutes shared Spring contexts. This scans the
 * source instead: it covers every class, cannot be defeated by context caching, and fails at the
 * moment someone writes {@code Instant.now()} rather than whenever that service happens to be
 * tested.
 *
 * <p>Test code is exempt — tests legitimately need real timestamps (for example a fresh clock in
 * {@code @BeforeEach}). The rule is about production behaviour being deterministic.
 */
class NoWallClockInProductionTest {

  /** Calls that read the machine clock directly. */
  private static final Pattern WALL_CLOCK =
      Pattern.compile(
          "\\b(Instant\\.now\\(\\)|LocalDateTime\\.now\\(\\)|LocalDate\\.now\\(\\)"
              + "|OffsetDateTime\\.now\\(\\)|ZonedDateTime\\.now\\(\\)"
              + "|System\\.currentTimeMillis\\(\\)|System\\.nanoTime\\(\\)"
              + "|new\\s+java\\.util\\.Date\\(\\)|new\\s+Date\\(\\))");

  /** `Instant.now(clock)` is the correct form and must not be flagged. */
  private static final Pattern WITH_CLOCK =
      Pattern.compile("now\\(\\s*[A-Za-z_][A-Za-z0-9_.]*\\s*\\)");

  @Test
  void productionCodeNeverReadsTheWallClock() throws IOException {
    Path production = Path.of("src", "main", "java");
    List<String> violations = new ArrayList<>();

    try (Stream<Path> files = Files.walk(production)) {
      for (Path file :
          files.filter(Files::isRegularFile).filter(p -> p.toString().endsWith(".java")).toList()) {
        List<String> lines = Files.readAllLines(file);
        for (int index = 0; index < lines.size(); index++) {
          String line = lines.get(index);
          String code = stripComment(line);
          if (code.isBlank() || !WALL_CLOCK.matcher(code).find()) {
            continue;
          }
          if (WITH_CLOCK.matcher(code).find()) {
            continue;
          }
          violations.add(production.relativize(file) + ":" + (index + 1) + "  " + code.strip());
        }
      }
    }

    assertThat(violations)
        .as(
            "Production code must read time from the injected Clock (use Instant.now(clock)), "
                + "never from the wall clock. See FEAT-003 T507.")
        .isEmpty();
  }

  @Test
  void theGuardActuallyRecognisesViolationsAndPermitsTheClockForm() {
    // Sanity-check the detector itself: a test that cannot fail is decoration.
    assertThat(violates("Instant now = Instant.now();")).isTrue();
    assertThat(violates("long started = System.currentTimeMillis();")).isTrue();
    assertThat(violates("var stamp = new Date();")).isTrue();
    assertThat(violates("Instant now = Instant.now(clock);")).isFalse();
    assertThat(violates("Instant now = Instant.now(clockOrSystem);")).isFalse();
    // Comments are not code.
    assertThat(violates("// Instant.now() is forbidden")).isFalse();
  }

  private static boolean violates(String code) {
    String stripped = stripComment(code);
    return WALL_CLOCK.matcher(stripped).find() && !WITH_CLOCK.matcher(stripped).find();
  }

  /** Drops everything from the first {@code //} so commented examples do not trip the guard. */
  private static String stripComment(String line) {
    int marker = line.indexOf("//");
    return marker >= 0 ? line.substring(0, marker) : line;
  }
}

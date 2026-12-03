package interview.guide;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ModuleDependencyTest {
  @Test
  @DisplayName("练习、试卷和面试模块遵守依赖方向")
  void practiceAndPaperModulesAreIndependent() throws IOException {
    assertNoDependencies("practice", List.of("interview", "resume"));
    assertNoDependencies("interview", List.of("resume"));
    assertNoDependencies("resume", List.of("interview"));
  }

  private void assertNoDependencies(String module, List<String> forbidden) throws IOException {
    Path root = Path.of("src/main/java/interview/guide/modules", module);
    try (Stream<Path> paths = Files.walk(root)) {
      for (Path path : paths.filter(file -> file.toString().endsWith(".java")).toList()) {
        String source = Files.readString(path);
        for (String dependency : forbidden) {
          assertThat(source).as(path.toString())
              .doesNotContain("interview.guide.modules." + dependency + ".");
        }
      }
    }
  }
}

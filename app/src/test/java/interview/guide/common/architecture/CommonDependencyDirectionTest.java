package interview.guide.common.architecture;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("公共代码依赖方向")
class CommonDependencyDirectionTest {
  @Test
  @DisplayName("common 不导入业务模块")
  void commonDoesNotImportModules() throws IOException {
    Path root = Path.of("src/main/java/interview/guide/common");
    Pattern forbidden = Pattern.compile(
        "(?m)^\\s*import\\s+(?:static\\s+)?interview\\.guide\\.modules\\.");
    List<Path> violations = new ArrayList<>();
    try (var paths = Files.walk(root)) {
      for (Path path : paths.filter(file -> file.toString().endsWith(".java")).toList()) {
        if (forbidden.matcher(Files.readString(path)).find()) {
          violations.add(path);
        }
      }
    }
    assertThat(violations).isEmpty();
  }
}

package interview.guide.modules.resume.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.model.HeadBucketRequest;
import java.net.URI;

@Tag("postgres")
class InputCandidatePostgresIntegrationTest {
  private static String url;
  private static String username;
  private static String password;

  @BeforeAll
  static void migrateIsolatedDatabase() {
    assertThat(System.getenv("GITHUB_ACTIONS")).isEqualTo("true");
    assertThat(System.getenv("RUNNER_ENVIRONMENT")).isEqualTo("github-hosted");
    assertThat(System.getenv("APP_IT_ISOLATED")).isEqualTo("true");
    url = System.getenv("SPRING_DATASOURCE_URL");
    username = System.getenv("SPRING_DATASOURCE_USERNAME");
    password = System.getenv("SPRING_DATASOURCE_PASSWORD");
    assertThat(url).isEqualTo("jdbc:postgresql://localhost:5432/smart_quiz_it");
    assertThat(username).isEqualTo("it");
    assertThat(System.getenv("REDIS_HOST")).isEqualTo("localhost");
    assertThat(System.getenv("REDIS_PORT")).isEqualTo("6379");
    assertThat(System.getenv("REDIS_DATABASE")).isEqualTo("2");
    assertThat(System.getenv("APP_STORAGE_ENDPOINT")).isEqualTo("http://localhost:9000");
    assertThat(System.getenv("APP_STORAGE_BUCKET")).isEqualTo("smart-quiz-it");
    Flyway.configure().dataSource(url, username, password).locations("classpath:db/migration")
        .load().migrate();
  }

  @Test
  @DisplayName("隔离服务身份与真实迁移可用")
  void isolatedServicesAndMigrations() throws Exception {
    try (var connection = DriverManager.getConnection(url, username, password);
         var statement = connection.createStatement();
         var result = statement.executeQuery("SELECT current_database(), to_regclass('paper_input_object_candidates')")) {
      assertThat(result.next()).isTrue();
      assertThat(result.getString(1)).isEqualTo("smart_quiz_it");
      assertThat(result.getString(2)).isEqualTo("paper_input_object_candidates");
    }
    try (var redis = new Socket("localhost", 6379)) {
      redis.getOutputStream().write("*2\r\n$6\r\nSELECT\r\n$1\r\n2\r\n".getBytes(StandardCharsets.US_ASCII));
      redis.getOutputStream().flush();
      assertThat(new String(redis.getInputStream().readNBytes(5), StandardCharsets.US_ASCII)).isEqualTo("+OK\r\n");
    }
    try (var s3 = S3Client.builder().endpointOverride(URI.create("http://localhost:9000"))
        .region(Region.US_EAST_1).forcePathStyle(true)
        .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(
            System.getenv("APP_STORAGE_ACCESS_KEY"), System.getenv("APP_STORAGE_SECRET_KEY"))))
        .build()) {
      s3.createBucket(CreateBucketRequest.builder().bucket("smart-quiz-it").build());
      s3.headBucket(HeadBucketRequest.builder().bucket("smart-quiz-it").build());
    }
  }

  @Test
  @DisplayName("候选并发插入受唯一键约束且回滚不会留下记录")
  void concurrentCandidatesAreUniqueAndRollback() throws Exception {
    String key = "test/" + UUID.randomUUID();
    String insert = "INSERT INTO paper_input_object_candidates "
        + "(object_key,paper_id,input_task_id,attempt_id,sha256,content_length,verified,created_at) "
        + "VALUES (?,1,'task','attempt',?,1,FALSE,CURRENT_TIMESTAMP) ON CONFLICT (object_key) DO NOTHING";
    try (var first = DriverManager.getConnection(url, username, password);
         var second = DriverManager.getConnection(url, username, password);
         var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      first.setAutoCommit(false);
      second.setAutoCommit(false);
      try (var firstInsert = first.prepareStatement(insert)) {
        firstInsert.setString(1, key);
        firstInsert.setString(2, "a".repeat(64));
        assertThat(firstInsert.executeUpdate()).isEqualTo(1);
      }
      var other = pool.submit(() -> {
        try (var secondInsert = second.prepareStatement(insert)) {
          secondInsert.setString(1, key);
          secondInsert.setString(2, "a".repeat(64));
          return secondInsert.executeUpdate();
        }
      });
      first.rollback();
      assertThat(other.get(10, TimeUnit.SECONDS)).isEqualTo(1);
      second.rollback();
      try (var query = first.prepareStatement("SELECT COUNT(*) FROM paper_input_object_candidates WHERE object_key = ?")) {
        query.setString(1, key);
        try (var result = query.executeQuery()) {
          assertThat(result.next()).isTrue();
          assertThat(result.getInt(1)).isZero();
        }
      }
    }
  }
}

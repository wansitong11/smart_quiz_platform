package interview.guide.modules.interview.repository;

import static org.assertj.core.api.Assertions.assertThat;

import interview.guide.common.model.AsyncTaskStatus;
import interview.guide.modules.practice.model.PracticePaperEntity;
import interview.guide.modules.practice.model.PracticeSessionEntity;
import interview.guide.modules.practice.repository.InterviewSessionRepository;
import java.time.LocalDateTime;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;

@Tag("postgres")
class EvaluationClaimPostgresIntegrationTest {
  @Test
  @DisplayName("并发重复消息只领取一次，恢复执行计数有上限且旧代次不能写入")
  void claimsAreAtomicAndBounded() throws Exception {
    assertThat(System.getenv("GITHUB_ACTIONS")).isEqualTo("true");
    assertThat(System.getenv("RUNNER_ENVIRONMENT")).isEqualTo("github-hosted");
    assertThat(System.getenv("APP_IT_ISOLATED")).isEqualTo("true");
    assertThat(System.getenv("SPRING_DATASOURCE_URL"))
        .isEqualTo("jdbc:postgresql://localhost:5432/smart_quiz_it");
    try (var context = new SpringApplicationBuilder(JpaConfig.class)
        .web(WebApplicationType.NONE)
        .profiles("test", "it")
        .properties("spring.autoconfigure.exclude=org.redisson.spring.starter.RedissonAutoConfigurationV4,"
            + "org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration,"
            + "org.springframework.boot.autoconfigure.data.redis.RedisRepositoriesAutoConfiguration")
        .run()) {
      InterviewSessionRepository repository = context.getBean(InterviewSessionRepository.class);
      PracticeSessionEntity session = new PracticeSessionEntity();
      String sessionId = UUID.randomUUID().toString();
      String taskId = UUID.randomUUID().toString();
      session.setSessionId(sessionId);
      session.setEvaluateTaskId(taskId);
      session.setEvaluateStatus(AsyncTaskStatus.PENDING);
      session.setStatus(PracticeSessionEntity.SessionStatus.COMPLETED);
      session.setTotalQuestions(1);
      repository.saveAndFlush(session);

      String firstAttempt = UUID.randomUUID().toString();
      String secondAttempt = UUID.randomUUID().toString();
      var start = new CountDownLatch(1);
      try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
        var first = pool.submit(() -> {
          start.await();
          return repository.claimEvaluateTask(sessionId, taskId, firstAttempt, LocalDateTime.now(), 4);
        });
        var second = pool.submit(() -> {
          start.await();
          return repository.claimEvaluateTask(sessionId, taskId, secondAttempt, LocalDateTime.now(), 4);
        });
        start.countDown();
        assertThat(first.get(10, TimeUnit.SECONDS) + second.get(10, TimeUnit.SECONDS)).isEqualTo(1);
      }
      PracticeSessionEntity claimed = repository.findBySessionId(sessionId).orElseThrow();
      assertThat(claimed.getEvaluateExecutionCount()).isEqualTo(1);
      String oldAttempt = claimed.getEvaluateAttemptId();
      assertThat(repository.resetEvaluateToPending(sessionId, oldAttempt)).isEqualTo(1);
      for (int execution = 2; execution <= 4; execution++) {
        String attempt = UUID.randomUUID().toString();
        assertThat(repository.claimEvaluateTask(sessionId, taskId, attempt, LocalDateTime.now(), 4)).isEqualTo(1);
        assertThat(repository.failEvaluateIfProcessing(sessionId, oldAttempt, "old")).isZero();
        assertThat(repository.resetEvaluateToPending(sessionId, attempt)).isEqualTo(1);
      }
      assertThat(repository.claimEvaluateTask(sessionId, taskId, UUID.randomUUID().toString(),
          LocalDateTime.now(), 4)).isZero();
      assertThat(repository.failExhaustedEvaluateTask(sessionId, taskId, 4, "limit")).isEqualTo(1);
      PracticeSessionEntity exhausted = repository.findBySessionId(sessionId).orElseThrow();
      assertThat(exhausted.getEvaluateExecutionCount()).isEqualTo(4);
      assertThat(exhausted.getEvaluateStatus()).isEqualTo(AsyncTaskStatus.FAILED);
    }
  }

  @EnableAutoConfiguration
  @EntityScan(basePackageClasses = {PracticePaperEntity.class, PracticeSessionEntity.class})
  @EnableJpaRepositories(basePackageClasses = InterviewSessionRepository.class)
  static class JpaConfig {}
}

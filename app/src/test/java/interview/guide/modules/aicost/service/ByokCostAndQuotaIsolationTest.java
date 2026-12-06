package interview.guide.modules.aicost.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import interview.guide.common.ai.AiCallContextHolder;
import interview.guide.common.ai.AiCallContextHolder.AiCallContext;
import interview.guide.common.ai.AiCostEstimateInput;
import interview.guide.common.ai.AiFeature;
import interview.guide.common.ai.AiRateLimitThrottle;
import interview.guide.common.config.LlmProviderProperties;
import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.modules.aicost.AiCostProperties;
import interview.guide.modules.aicost.dto.AiUsageDtos.QuotaView;
import interview.guide.modules.aicost.model.AiCallEventEntity;
import interview.guide.modules.aicost.model.AiUsageOperationEntity;
import interview.guide.modules.aicost.repository.AiCallEventRepository;
import interview.guide.modules.aicost.repository.AiModelPriceRepository;
import interview.guide.modules.aicost.repository.AiUsageOperationRepository;
import interview.guide.modules.auth.model.UserTier;
import interview.guide.modules.llmprovider.model.UserAiModelConfigEntity;
import interview.guide.modules.llmprovider.service.UserByokStatusResolver;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;

@DisplayName("BYOK 计费、配额与并发隔离")
class ByokCostAndQuotaIsolationTest {

  @AfterEach
  void clearContext() {
    AiCallContextHolder.clear();
  }

  @Nested
  @DisplayName("AiBudgetService 预算预占与平台兜底拦截")
  class BudgetIsolationTests {

    @Test
    @DisplayName("启用 TEXT BYOK 的免费用户发起文本功能直接 PASS 且不访问平台 Redis 池")
    void textByokUserBypassesPlatformPoolEvenWhenExhausted() {
      RedissonClient redisson = mock(RedissonClient.class);
      AiUsageOperationRepository opRepo = mock(AiUsageOperationRepository.class);
      AiCostEstimator estimator = mock(AiCostEstimator.class);
      UserAccessPolicy accessPolicy = mock(UserAccessPolicy.class);
      AiQuotaConfigService quotaConfig = mock(AiQuotaConfigService.class);
      AiMonthlyUsageService monthlyUsage = mock(AiMonthlyUsageService.class);
      UserByokStatusResolver byokResolver = mock(UserByokStatusResolver.class);

      when(byokResolver.isUserUsingByok(10L, UserAiModelConfigEntity.TEXT)).thenReturn(true);

      AiBudgetService budgetService = new AiBudgetService(
          redisson, opRepo, estimator, accessPolicy, quotaConfig, monthlyUsage, byokResolver);

      AiBudgetService.BudgetDecision qaDecision = budgetService.reserve(
          "op-qa-1", 10L, AiFeature.KB_QA, new BigDecimal("0.50"));
      AiBudgetService.BudgetDecision quizDecision = budgetService.reserve(
          "op-quiz-1", 10L, AiFeature.QUIZ_GENERATE, new BigDecimal("0.80"));

      assertThat(qaDecision).isEqualTo(AiBudgetService.BudgetDecision.PASS);
      assertThat(quizDecision).isEqualTo(AiBudgetService.BudgetDecision.PASS);
      verifyNoInteractions(redisson, quotaConfig, monthlyUsage);

      ArgumentCaptor<AiUsageOperationEntity> captor =
          ArgumentCaptor.forClass(AiUsageOperationEntity.class);
      verify(opRepo, org.mockito.Mockito.times(2)).save(captor.capture());
      assertThat(captor.getAllValues()).allSatisfy(op -> assertThat(op.getExempt()).isTrue());
    }

    @Test
    @DisplayName("关闭平台兜底时，未配 BYOK 免费用户调用文本功能直接抛 AI_BYOK_REQUIRED")
    void rejectsFreeUserWithoutByokWhenPlatformFallbackDisabled() throws Exception {
      RedissonClient redisson = mock(RedissonClient.class);
      RLock lock = mock(RLock.class);
      when(redisson.getLock(anyString())).thenReturn(lock);
      when(lock.tryLock(anyLong(), anyLong(), eq(TimeUnit.SECONDS))).thenReturn(true);

      AiUsageOperationRepository opRepo = mock(AiUsageOperationRepository.class);
      AiCostEstimator estimator = mock(AiCostEstimator.class);
      UserAccessPolicy accessPolicy = mock(UserAccessPolicy.class);
      AiQuotaConfigService quotaConfig = mock(AiQuotaConfigService.class);
      AiMonthlyUsageService monthlyUsage = mock(AiMonthlyUsageService.class);
      UserByokStatusResolver byokResolver = mock(UserByokStatusResolver.class);

      when(accessPolicy.isExempt(20L)).thenReturn(false);
      when(byokResolver.isUserUsingByok(20L, UserAiModelConfigEntity.TEXT)).thenReturn(false);
      when(byokResolver.isAllowPlatformFallback()).thenReturn(false);

      AiBudgetService budgetService = new AiBudgetService(
          redisson, opRepo, estimator, accessPolicy, quotaConfig, monthlyUsage, byokResolver);

      assertThatThrownBy(() -> budgetService.reserveOrThrow(
          "op-qa-block", 20L, AiFeature.KB_QA,
          new AiCostEstimateInput(null, null, 1000L, null, null)))
          .isInstanceOf(BusinessException.class)
          .extracting(e -> ((BusinessException) e).getCode())
          .isEqualTo(ErrorCode.AI_BYOK_REQUIRED.getCode());

      verify(opRepo, never()).save(any());
      verify(quotaConfig, never()).perUserCny();
    }

    @Test
    @DisplayName("关闭平台兜底时，KB_VECTORIZE 与管理员/授权用户不被 AI_BYOK_REQUIRED 拦截")
    void doesNotBlockVectorizeOrExemptUserWhenFallbackDisabled() throws Exception {
      RedissonClient redisson = mock(RedissonClient.class);
      RLock lock = mock(RLock.class);
      when(redisson.getLock(anyString())).thenReturn(lock);
      when(lock.tryLock(anyLong(), anyLong(), eq(TimeUnit.SECONDS))).thenReturn(true);

      AiUsageOperationRepository opRepo = mock(AiUsageOperationRepository.class);
      AiCostEstimator estimator = mock(AiCostEstimator.class);
      UserAccessPolicy accessPolicy = mock(UserAccessPolicy.class);
      AiQuotaConfigService quotaConfig = mock(AiQuotaConfigService.class);
      AiMonthlyUsageService monthlyUsage = mock(AiMonthlyUsageService.class);
      UserByokStatusResolver byokResolver = mock(UserByokStatusResolver.class);

      when(estimator.estimate(any(), any())).thenReturn(new BigDecimal("0.01"));
      when(quotaConfig.perUserCny()).thenReturn(BigDecimal.ZERO);
      when(accessPolicy.isExempt(21L)).thenReturn(false);
      when(accessPolicy.isExempt(1L)).thenReturn(true);

      AiBudgetService budgetService = new AiBudgetService(
          redisson, opRepo, estimator, accessPolicy, quotaConfig, monthlyUsage, byokResolver);

      budgetService.reserveOrThrow("op-vec-1", 21L, AiFeature.KB_VECTORIZE,
          new AiCostEstimateInput(null, null, null, 10L, null));
      budgetService.reserveOrThrow("op-admin-1", 1L, AiFeature.KB_QA,
          new AiCostEstimateInput(null, null, 1000L, null, null));

      verify(opRepo, org.mockito.Mockito.times(2)).save(any());
    }

    @Test
    @DisplayName("PAPER_IMPORT 纯文字仅需 TEXT BYOK，含图片页需 TEXT + VISION 均启用 BYOK")
    void paperImportByokExemptionDependsOnPageCount() {
      UserByokStatusResolver byokResolver = mock(UserByokStatusResolver.class);
      when(byokResolver.isUserUsingByok(30L, UserAiModelConfigEntity.TEXT)).thenReturn(true);
      when(byokResolver.isUserUsingByok(30L, UserAiModelConfigEntity.VISION)).thenReturn(false);

      AiBudgetService budgetService = new AiBudgetService(
          mock(RedissonClient.class),
          mock(AiUsageOperationRepository.class),
          mock(AiCostEstimator.class),
          mock(UserAccessPolicy.class),
          mock(AiQuotaConfigService.class),
          mock(AiMonthlyUsageService.class),
          byokResolver);

      assertThat(budgetService.isByokExempt(
          30L, AiFeature.PAPER_IMPORT, new AiCostEstimateInput(0L, null, null, null, null)))
          .isTrue();
      assertThat(budgetService.isByokExempt(
          30L, AiFeature.PAPER_IMPORT, new AiCostEstimateInput(2L, null, null, null, null)))
          .isFalse();

      when(byokResolver.isUserUsingByok(30L, UserAiModelConfigEntity.VISION)).thenReturn(true);
      assertThat(budgetService.isByokExempt(
          30L, AiFeature.PAPER_IMPORT, new AiCostEstimateInput(2L, null, null, null, null)))
          .isTrue();
    }
  }

  @Nested
  @DisplayName("AiCallRecorder BYOK 计量与并发冷却隔离")
  class CallRecorderIsolationTests {

    @Test
    @DisplayName("BYOK 调用写入 USER_BYOK 与 0 成本，跳过平台预算与冷却闸门，但保留单用户 usageGate")
    void byokCallSkipsPlatformGatesAndRecordsZeroPlatformCost() {
      AiCostProperties properties = new AiCostProperties();
      properties.setEnabled(true);
      AiUsageGate usageGate = mock(AiUsageGate.class);
      AiCostCalculator costCalculator = mock(AiCostCalculator.class);
      AiLedgerWriter ledgerWriter = mock(AiLedgerWriter.class);
      AiBudgetService budgetService = mock(AiBudgetService.class);
      FreeModelConcurrencyGate freeGate = mock(FreeModelConcurrencyGate.class);
      ProviderConcurrencyGate providerGate = mock(ProviderConcurrencyGate.class);
      AiRateLimitThrottle rateLimitThrottle = mock(AiRateLimitThrottle.class);

      when(usageGate.tryAcquire(eq(AiFeature.KB_QA), eq(88L), anyLong())).thenReturn(true);

      AiCallRecorder recorder = new AiCallRecorder(
          properties, usageGate, costCalculator, ledgerWriter,
          budgetService, freeGate, providerGate, rateLimitThrottle);

      AiCallContextHolder.set(new AiCallContext(
          88L, AiFeature.KB_QA, "qa", "req-byok-1", "op-byok-1", "SYNC"));

      ChatClientRequest request = mock(ChatClientRequest.class);
      ChatClientResponse response = mock(ChatClientResponse.class);
      CallAdvisorChain chain = mock(CallAdvisorChain.class);
      when(chain.nextCall(request)).thenReturn(response);

      CallAdvisor advisor = (CallAdvisor) recorder.chatAdvisor(
          "byok:dashscope", "qwen-plus", "TEXT");
      ChatClientResponse result = advisor.adviseCall(request, chain);

      assertThat(result).isSameAs(response);
      verify(usageGate).tryAcquire(eq(AiFeature.KB_QA), eq(88L), anyLong());
      verify(usageGate).release(AiFeature.KB_QA, 88L);
      verifyNoInteractions(budgetService, freeGate, providerGate, rateLimitThrottle, costCalculator);

      ArgumentCaptor<AiCallEventEntity> captor = ArgumentCaptor.forClass(AiCallEventEntity.class);
      verify(ledgerWriter).record(captor.capture());
      AiCallEventEntity saved = captor.getValue();
      assertThat(saved.getBillingSource()).isEqualTo(AiCallEventEntity.BILLING_USER_BYOK);
      assertThat(saved.getEstimatedCost()).isEqualByComparingTo(BigDecimal.ZERO);
      assertThat(saved.getCurrency()).isEqualTo("CNY");
      assertThat(saved.getPriceVersion()).isEqualTo("byok");
      assertThat(saved.isEstimated()).isFalse();
      assertThat(saved.getProvider()).isEqualTo("byok:dashscope");
    }
  }

  @Nested
  @DisplayName("AiMonthlyUsageService / QuotaView / FreeModelConcurrencyGate 隔离")
  class MonthlyAndQuotaTests {

    @Test
    @DisplayName("月度花费统计跳过 USER_BYOK 与 byok: 前缀记录，只汇总 PLATFORM 费用")
    void monthlyUsageSkipsUserByokEvents() {
      AiCallEventRepository eventRepo = mock(AiCallEventRepository.class);
      AiModelPriceRepository priceRepo = mock(AiModelPriceRepository.class);
      AiCostCalculator costCalculator = mock(AiCostCalculator.class);

      AiCallEventEntity platformEvent = AiCallEventEntity.builder()
          .provider("deepseek")
          .model("deepseek-chat")
          .modality("TEXT")
          .billingSource(AiCallEventEntity.BILLING_PLATFORM)
          .currency("CNY")
          .estimatedCost(new BigDecimal("0.420000"))
          .occurredAt(Instant.now())
          .build();
      AiCallEventEntity byokBySource = AiCallEventEntity.builder()
          .provider("dashscope")
          .model("qwen-plus")
          .modality("TEXT")
          .billingSource(AiCallEventEntity.BILLING_USER_BYOK)
          .currency("CNY")
          .estimatedCost(new BigDecimal("9.990000"))
          .occurredAt(Instant.now())
          .build();
      AiCallEventEntity byokByProvider = AiCallEventEntity.builder()
          .provider("byok:openai")
          .model("gpt-4o-mini")
          .modality("TEXT")
          .billingSource(AiCallEventEntity.BILLING_PLATFORM)
          .currency("CNY")
          .estimatedCost(new BigDecimal("5.550000"))
          .occurredAt(Instant.now())
          .build();

      when(eventRepo.findByUserIdAndOccurredAtGreaterThanEqualAndOccurredAtLessThan(
          eq(7L), any(Instant.class), any(Instant.class)))
          .thenReturn(List.of(platformEvent, byokBySource, byokByProvider));
      when(priceRepo.findActive(any(Instant.class))).thenReturn(List.of());

      AiMonthlyUsageService service =
          new AiMonthlyUsageService(eventRepo, priceRepo, costCalculator);

      assertThat(service.currentMonthCny(7L)).isEqualByComparingTo("0.420000");
    }

    @Test
    @DisplayName("QuotaView 正确返回 usingByokText / usingByokVision / allowPlatformFallback")
    void quotaViewPopulatesByokFlags() {
      AiCostEstimator estimator = mock(AiCostEstimator.class);
      AiBudgetService budgetService = mock(AiBudgetService.class);
      UserAccessPolicy accessPolicy = mock(UserAccessPolicy.class);
      UserByokStatusResolver byokResolver = mock(UserByokStatusResolver.class);

      when(accessPolicy.tier(9L)).thenReturn(UserTier.FREE);
      when(accessPolicy.isExempt(9L)).thenReturn(false);
      when(budgetService.monthlyQuotaCny(9L)).thenReturn(new BigDecimal("5.00"));
      when(budgetService.percentUsed(9L)).thenReturn(new BigDecimal("12.50"));
      when(byokResolver.isUserUsingByok(9L, UserAiModelConfigEntity.TEXT)).thenReturn(true);
      when(byokResolver.isUserUsingByok(9L, UserAiModelConfigEntity.VISION)).thenReturn(false);
      when(byokResolver.isAllowPlatformFallback()).thenReturn(false);

      AiUsageEstimateService service = new AiUsageEstimateService(
          estimator, budgetService, accessPolicy, byokResolver);
      QuotaView view = service.quota(9L);

      assertThat(view.tier()).isEqualTo("FREE");
      assertThat(view.unlimited()).isFalse();
      assertThat(view.percent()).isEqualByComparingTo("12.50");
      assertThat(view.usingByokText()).isTrue();
      assertThat(view.usingByokVision()).isFalse();
      assertThat(view.allowPlatformFallback()).isFalse();
    }

    @Test
    @DisplayName("FreeModelConcurrencyGate 对 byok: 前缀 Provider 永远返回 false")
    void freeModelGateReturnsFalseForByokProvider() {
      FreeModelConcurrencyProperties properties = new FreeModelConcurrencyProperties();
      properties.setEnabled(true);
      AiCostCalculator costCalculator = mock(AiCostCalculator.class);
      LlmProviderProperties providerProperties = new LlmProviderProperties();

      FreeModelConcurrencyGate gate = new FreeModelConcurrencyGate(
          properties, costCalculator, providerProperties);

      assertThat(gate.isFree("byok:siliconflow", "Qwen/Qwen3-8B", "TEXT")).isFalse();
      verifyNoInteractions(costCalculator);
    }
  }
}

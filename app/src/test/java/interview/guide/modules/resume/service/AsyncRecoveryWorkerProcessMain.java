package interview.guide.modules.resume.service;

import interview.guide.common.async.BoundedExecutor;
import interview.guide.common.async.BoundedExecutorFactory;
import interview.guide.common.async.StreamConsumerProperties;
import interview.guide.common.async.StreamWorkerRegistry;
import interview.guide.common.async.recovery.VectorizeRecoveryProperties;
import interview.guide.common.config.StorageConfigProperties;
import interview.guide.common.evaluation.EvaluationReport;
import interview.guide.common.evaluation.QaRecord;
import interview.guide.common.evaluation.UnifiedEvaluationService;
import interview.guide.common.transaction.TransactionalExecutor;
import interview.guide.infrastructure.file.ContentTypeDetectionService;
import interview.guide.infrastructure.file.DocumentParseService;
import interview.guide.infrastructure.file.FileHashService;
import interview.guide.infrastructure.file.FileStorageService;
import interview.guide.infrastructure.redis.InterviewSessionCache;
import interview.guide.infrastructure.redis.RedisService;
import interview.guide.common.ai.LlmProviderRegistry;
import interview.guide.modules.auth.security.OwnerScope;
import interview.guide.modules.interview.listener.EvaluateStreamConsumer;
import interview.guide.modules.interview.listener.InterviewQuestionGenStreamConsumer;
import interview.guide.modules.interview.service.AnswerEvaluationService;
import interview.guide.modules.interview.service.InterviewEvaluationFinishService;
import interview.guide.modules.interview.service.InterviewQuestionService;
import interview.guide.modules.interview.service.SessionQuestionGenerationService;
import interview.guide.modules.interview.skill.InterviewSkillService;
import interview.guide.modules.knowledgebase.listener.QuestionGenStreamConsumer;
import interview.guide.modules.knowledgebase.listener.QuestionGenStreamProducer;
import interview.guide.modules.knowledgebase.listener.VectorizeStreamConsumer;
import interview.guide.modules.knowledgebase.model.KnowledgeBaseEntity;
import interview.guide.modules.knowledgebase.model.KnowledgeBaseQuestionEntity;
import interview.guide.modules.knowledgebase.model.QuestionGenerationConfig;
import interview.guide.modules.knowledgebase.repository.KnowledgeBaseQuestionRepository;
import interview.guide.modules.knowledgebase.repository.KnowledgeBaseRepository;
import interview.guide.modules.knowledgebase.repository.VectorRepository;
import interview.guide.modules.knowledgebase.service.KbCategoryService;
import interview.guide.modules.knowledgebase.service.KnowledgeBaseAccessService;
import interview.guide.modules.knowledgebase.service.KnowledgeBaseContentExtractor;
import interview.guide.modules.knowledgebase.service.KnowledgeBaseParseService;
import interview.guide.modules.knowledgebase.service.KnowledgeBasePersistenceService;
import interview.guide.modules.knowledgebase.service.KnowledgeBaseQuestionGenerationService;
import interview.guide.modules.knowledgebase.service.KnowledgeBaseVectorProperties;
import interview.guide.modules.knowledgebase.service.KnowledgeBaseVectorService;
import interview.guide.modules.knowledgebase.service.KnowledgeBaseQueryProperties;
import interview.guide.modules.knowledgebase.service.MarkdownSectionParser;
import interview.guide.modules.knowledgebase.service.QuestionGenerationStateService;
import interview.guide.modules.knowledgebase.service.SectionChunker;
import interview.guide.modules.practice.model.InterviewQuestionDTO;
import interview.guide.modules.practice.model.InterviewReportDTO;
import interview.guide.modules.practice.model.PaperTree;
import interview.guide.modules.practice.port.PaperQueryPort;
import interview.guide.modules.practice.port.PracticeSessionPort;
import interview.guide.modules.practice.repository.InterviewAnswerRepository;
import interview.guide.modules.practice.repository.InterviewSessionRepository;
import interview.guide.modules.practice.service.InterviewPersistenceService;
import interview.guide.modules.practice.service.InterviewSessionService;
import interview.guide.modules.quiz.config.QuizProperties;
import interview.guide.modules.quiz.repository.WrongQuestionAttemptEventRepository;
import interview.guide.modules.quiz.repository.WrongQuestionBackfillRepository;
import interview.guide.modules.quiz.repository.WrongQuestionRepository;
import interview.guide.modules.quiz.service.QuizCatalogService;
import interview.guide.modules.quiz.service.WrongQuestionBookService;
import interview.guide.modules.resume.document.AssetKind;
import interview.guide.modules.resume.document.AssetRole;
import interview.guide.modules.resume.document.DocAsset;
import interview.guide.modules.resume.document.DocumentParser;
import interview.guide.modules.resume.document.ParsedDocument;
import interview.guide.modules.resume.document.ParsedPage;
import interview.guide.modules.resume.listener.PaperExtractionStreamConsumer;
import interview.guide.modules.resume.listener.PaperExtractionStreamProducer;
import interview.guide.modules.resume.listener.PaperInputRouteDispatcher;
import interview.guide.modules.resume.listener.PaperInputStreamConsumer;
import interview.guide.modules.resume.listener.PaperInputStreamProducer;
import interview.guide.modules.resume.listener.PaperRecognitionStreamConsumer;
import interview.guide.modules.resume.listener.PaperRecognitionStreamProducer;
import interview.guide.modules.resume.mapper.ResumeMapper;
import interview.guide.modules.resume.model.PageRecognition;
import interview.guide.modules.resume.model.PageSource;
import interview.guide.modules.resume.model.PaperPageEntity;
import interview.guide.modules.resume.repository.PaperAssetRepository;
import interview.guide.modules.resume.repository.PaperInputFileRepository;
import interview.guide.modules.resume.repository.PaperPageRepository;
import interview.guide.modules.resume.repository.ResumeAnalysisRepository;
import interview.guide.modules.resume.repository.ResumeRepository;
import interview.guide.modules.voiceinterview.config.VoiceInterviewProperties;
import interview.guide.modules.voiceinterview.listener.VoiceEvaluateStreamConsumer;
import interview.guide.modules.voiceinterview.listener.VoiceEvaluateStreamProducer;
import interview.guide.modules.voiceinterview.repository.VoiceEvaluationVersionRepository;
import interview.guide.modules.voiceinterview.repository.VoiceInterviewEvaluationRepository;
import interview.guide.modules.voiceinterview.repository.VoiceInterviewMessageRepository;
import interview.guide.modules.voiceinterview.repository.VoiceInterviewSessionRepository;
import interview.guide.modules.voiceinterview.service.VoiceEvaluationFinishService;
import interview.guide.modules.voiceinterview.service.VoiceInterviewEvaluationService;
import interview.guide.modules.voiceinterview.service.VoiceInterviewService;
import io.micrometer.core.instrument.MeterRegistry;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import javax.imageio.ImageIO;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * 隔离 CI 专用的独立 worker 子进程入口：每个进程只启动单条链路的真实 StreamConsumer，
 * 以便父测试使用 {@link Process#destroyForcibly()} 真实强杀 worker 并观察恢复闭环。
 */
public final class AsyncRecoveryWorkerProcessMain {

  private static String mode = "HEALTHY";
  private static Path readyFile;

  private AsyncRecoveryWorkerProcessMain() {
  }

  public static void main(String[] args) throws Exception {
    if (args.length < 3) {
      throw new IllegalArgumentException("Usage: <link A-H> <FAULT|HEALTHY> <readyFile>");
    }
    String link = args[0];
    mode = args[1];
    readyFile = Path.of(args[2]);

    assertIsolatedEnvironment();

    Class<?> linkConfig = switch (link) {
      case "A" -> LinkAConfig.class;
      case "B" -> LinkBConfig.class;
      case "C" -> LinkCConfig.class;
      case "D" -> LinkDConfig.class;
      case "E" -> LinkEConfig.class;
      case "F" -> LinkFConfig.class;
      case "G" -> LinkGConfig.class;
      case "H" -> LinkHConfig.class;
      default -> throw new IllegalArgumentException("Unsupported link: " + link);
    };

    ConfigurableApplicationContext context = new SpringApplicationBuilder(BaseInfraConfig.class, linkConfig)
        .web(WebApplicationType.NONE)
        .profiles("test", "it")
        .properties(
            "spring.flyway.enabled=false",
            "spring.autoconfigure.exclude=org.redisson.spring.starter.RedissonAutoConfigurationV4,"
                + "org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration,"
                + "org.springframework.boot.autoconfigure.data.redis.RedisRepositoriesAutoConfiguration")
        .run();

    Runtime.getRuntime().addShutdownHook(new Thread(context::close, "worker-shutdown-hook"));
    if ("HEALTHY".equals(mode)) {
      signalReady("healthy-started");
    }
    new CountDownLatch(1).await();
  }

  private static void assertIsolatedEnvironment() {
    assertThat(System.getenv("GITHUB_ACTIONS")).isEqualTo("true");
    assertThat(System.getenv("RUNNER_ENVIRONMENT")).isEqualTo("github-hosted");
    assertThat(System.getenv("APP_IT_ISOLATED")).isEqualTo("true");
    assertThat(System.getenv("SPRING_DATASOURCE_URL"))
        .isEqualTo("jdbc:postgresql://localhost:5432/smart_quiz_it");
    assertThat(System.getenv("REDIS_HOST")).isEqualTo("localhost");
    assertThat(System.getenv("REDIS_PORT")).isEqualTo("6379");
    assertThat(System.getenv("REDIS_DATABASE")).isEqualTo("2");
    assertThat(System.getenv("APP_STORAGE_ENDPOINT")).isEqualTo("http://localhost:9000");
    assertThat(System.getenv("APP_STORAGE_BUCKET")).isEqualTo("smart-quiz-it");
  }

  private static void signalReady(String marker) {
    try {
      Path parent = readyFile.getParent();
      if (parent != null) {
        Files.createDirectories(parent);
      }
      Files.writeString(readyFile, marker, StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new IllegalStateException("Failed to write ready file: " + readyFile, e);
    }
  }

  private static void signalFaultAndWaitForKill(String marker) {
    signalReady(marker);
    try {
      Thread.sleep(180_000L);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private static boolean isFaultMode() {
    return "FAULT".equals(mode);
  }

  private static byte[] sampleJpegBytes() {
    try {
      BufferedImage image = new BufferedImage(200, 200, BufferedImage.TYPE_INT_RGB);
      Graphics2D g = image.createGraphics();
      try {
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, 200, 200);
        g.setColor(Color.BLACK);
        g.drawRect(30, 60, 100, 80);
      } finally {
        g.dispose();
      }
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      ImageIO.write(image, "jpg", out);
      return out.toByteArray();
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  private static InterviewQuestionDTO sampleQuestion(int index) {
    return new InterviewQuestionDTO(
        index,
        "1. 下列关于事务隔离级别的说法正确的是？",
        "SINGLE_CHOICE",
        "数据库",
        "事务",
        null,
        null,
        null,
        false,
        null,
        "A",
        List.of("隔离级别"),
        "选对得 5 分",
        null,
        5,
        InterviewQuestionDTO.TYPE_SINGLE_CHOICE,
        List.of(
            new InterviewQuestionDTO.QuestionOption("A", "可重复读"),
            new InterviewQuestionDTO.QuestionOption("B", "读未提交")),
        "A 选项正确。",
        null,
        null,
        null,
        null,
        null,
        false);
  }

  @Configuration
  @EnableAutoConfiguration
  @EnableTransactionManagement(proxyTargetClass = true)
  @EntityScan(basePackages = {
      "interview.guide.modules.practice.model",
      "interview.guide.modules.resume.model",
      "interview.guide.modules.knowledgebase.model",
      "interview.guide.modules.voiceinterview.model",
      "interview.guide.modules.quiz.model"
  })
  @EnableJpaRepositories(basePackages = {
      "interview.guide.modules.practice.repository",
      "interview.guide.modules.resume.repository",
      "interview.guide.modules.knowledgebase.repository",
      "interview.guide.modules.voiceinterview.repository",
      "interview.guide.modules.quiz.repository"
  })
  static class BaseInfraConfig {

    @Bean
    ObjectMapper objectMapper() {
      return new ObjectMapper();
    }

    @Bean(destroyMethod = "shutdown")
    RedissonClient redissonClient() {
      Config config = new Config();
      config.useSingleServer()
          .setAddress("redis://" + System.getenv("REDIS_HOST") + ":" + System.getenv("REDIS_PORT"))
          .setDatabase(Integer.parseInt(System.getenv("REDIS_DATABASE")))
          .setConnectionMinimumIdleSize(1)
          .setConnectionPoolSize(8);
      return Redisson.create(config);
    }

    @Bean
    RedisService redisService(RedissonClient redissonClient) {
      return new RedisService(redissonClient);
    }

    @Bean
    TransactionalExecutor transactionalExecutor() {
      return new TransactionalExecutor();
    }

    @Bean
    BoundedExecutorFactory boundedExecutorFactory(ObjectProvider<MeterRegistry> meterRegistryProvider) {
      return new BoundedExecutorFactory(meterRegistryProvider);
    }

    @Bean
    StreamConsumerProperties streamConsumerProperties() {
      return new StreamConsumerProperties();
    }

    @Bean(destroyMethod = "close")
    StreamWorkerRegistry streamWorkerRegistry(
        BoundedExecutorFactory executorFactory,
        StreamConsumerProperties properties,
        RedisService redisService,
        ObjectProvider<MeterRegistry> meterRegistryProvider) {
      return new StreamWorkerRegistry(executorFactory, properties, redisService, meterRegistryProvider);
    }

    @Bean
    OwnerScope ownerScope() {
      return new OwnerScope();
    }

    @Bean
    StorageConfigProperties storageConfigProperties() {
      StorageConfigProperties props = new StorageConfigProperties();
      props.setEndpoint(System.getenv("APP_STORAGE_ENDPOINT"));
      props.setAccessKey(System.getenv("APP_STORAGE_ACCESS_KEY"));
      props.setSecretKey(System.getenv("APP_STORAGE_SECRET_KEY"));
      props.setBucket(System.getenv("APP_STORAGE_BUCKET"));
      props.setAutoCreateBucket(false);
      return props;
    }

    @Bean(destroyMethod = "close")
    S3Client s3Client(StorageConfigProperties storageConfig) {
      return S3Client.builder()
          .endpointOverride(URI.create(storageConfig.getEndpoint()))
          .region(Region.of(storageConfig.getRegion()))
          .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(
              storageConfig.getAccessKey(), storageConfig.getSecretKey())))
          .forcePathStyle(true)
          .build();
    }

    @Bean
    FileStorageService fileStorageService(S3Client s3Client, StorageConfigProperties storageConfig) {
      return new FileStorageService(s3Client, storageConfig);
    }
  }

  @Configuration
  static class LinkAConfig {

    @Bean
    @Primary
    FileStorageService faultAwareStorage(S3Client s3Client, StorageConfigProperties storageConfig) {
      return new FileStorageService(s3Client, storageConfig) {
        @Override
        public String uploadPageImageAtKey(String fileKey, byte[] jpeg, String contentSha256) {
          if (isFaultMode()) {
            signalFaultAndWaitForKill("linkA-page-upload:" + fileKey);
          }
          return super.uploadPageImageAtKey(fileKey, jpeg, contentSha256);
        }
      };
    }

    @Bean
    PaperInputObjectService paperInputObjectService(
        FileStorageService faultAwareStorage,
        ResumeRepository papers,
        JdbcTemplate jdbc,
        TransactionalExecutor transactions) {
      return new PaperInputObjectService(faultAwareStorage, papers, jdbc, transactions);
    }

    @Bean
    PaperOptionTileWriteService paperOptionTileWriteService(
        PaperAssetRepository assets,
        ResumeRepository papers,
        FileStorageService faultAwareStorage,
        JdbcTemplate jdbc,
        TransactionalExecutor transactions) {
      return new PaperOptionTileWriteService(assets, papers, faultAwareStorage, jdbc, transactions);
    }

    @Bean
    PaperAssetService paperAssetService(
        PaperAssetRepository assetRepository,
        FileStorageService faultAwareStorage,
        PaperInputObjectService inputObjects,
        PaperOptionTileWriteService optionTiles) {
      return new PaperAssetService(assetRepository, faultAwareStorage, inputObjects, null, optionTiles);
    }

    @Bean
    PaperRecognitionService paperRecognitionService(
        OwnerScope ownerScope,
        ResumeRepository papers,
        PaperPageRepository pages,
        FileStorageService faultAwareStorage,
        PaperAssetService assetService,
        PaperInputObjectService inputObjects,
        ObjectMapper objectMapper) {
      return new PaperRecognitionService(
          ownerScope, papers, pages, faultAwareStorage, mock(FileHashService.class),
          new ContentTypeDetectionService(), null, new PageImageNormalizer(),
          new PaperTableRegionDetector(), new PaperFigureCropResolver(),
          new PaperVisualBlockResolver(), new PaperMissingStemAssetResolver(),
          new PaperLayoutAssetResolver(), new PageRecognitionValidator(), new PageTextMerger(),
          List.of(), assetService, null, inputObjects, null, null, null, null, null, null, null,
          null, null, null, null, null, null, new PaperUploadProperties(), objectMapper);
    }

    @Bean
    PaperInputQuotaService paperInputQuotaService(ResumeRepository papers, JdbcTemplate jdbc) {
      return new PaperInputQuotaService(papers, jdbc);
    }

    @Bean
    PaperInputPublishService paperInputPublishService(
        ResumeRepository papers,
        PaperPageRepository pages,
        PaperAssetRepository assets,
        JdbcTemplate jdbc) {
      return new PaperInputPublishService(papers, pages, assets, new PageTextMerger(), jdbc);
    }

    @Bean
    PaperRecognitionStreamProducer paperRecognitionStreamProducer(
        RedisService redisService, ResumeRepository papers) {
      return new PaperRecognitionStreamProducer(redisService, papers);
    }

    @Bean
    PaperExtractionStreamProducer paperExtractionStreamProducer(
        RedisService redisService,
        ResumeRepository papers,
        TransactionalExecutor transactions) {
      return new PaperExtractionStreamProducer(redisService, papers, transactions);
    }

    @Bean
    PaperInputRouteDispatcher paperInputRouteDispatcher(
        JdbcTemplate jdbc,
        ResumeRepository papers,
        PaperRecognitionStreamProducer recognition,
        PaperExtractionStreamProducer extraction) {
      return new PaperInputRouteDispatcher(jdbc, papers, recognition, extraction);
    }

    @Bean
    DocumentParser pdfTestParser() {
      return new DocumentParser() {
        @Override
        public boolean supports(String contentType, String filename) {
          return filename != null && filename.endsWith(".pdf");
        }

        @Override
        public ParsedDocument parse(byte[] bytes, String filename, String contentType) {
          byte[] jpeg = sampleJpegBytes();
          DocAsset figure = DocAsset.figure("p1a1", jpeg, "1. 如图", 200, 200);
          return new ParsedDocument(
              "PDF_SCAN",
              List.of(new ParsedPage(1, PageSource.IMAGE, List.of(), List.of(figure), jpeg, false, null)),
              List.of());
        }
      };
    }

    @Bean
    PaperInputProcessingService paperInputProcessingService(
        ResumeRepository papers,
        PaperInputFileRepository inputFiles,
        PaperRecognitionService recognitionService,
        PaperRecognitionStreamProducer recognitionProducer,
        FileStorageService faultAwareStorage,
        List<DocumentParser> parsers,
        TransactionalExecutor transactions,
        PaperInputQuotaService quotaService,
        PaperInputPublishService publishService,
        PaperInputRouteDispatcher routeDispatcher) {
      return new PaperInputProcessingService(
          papers, inputFiles, recognitionService, recognitionProducer, faultAwareStorage,
          new ContentTypeDetectionService(), parsers, transactions, new PaperUploadProperties(),
          quotaService, publishService, routeDispatcher);
    }

    @Bean
    PaperInputStreamConsumer paperInputStreamConsumer(
        RedisService redisService,
        StreamWorkerRegistry registry,
        ResumeRepository papers,
        PaperInputProcessingService processingService) {
      return new PaperInputStreamConsumer(redisService, registry, papers, processingService);
    }
  }

  @Configuration
  static class LinkBConfig {

    @Bean
    PaperContentGuard paperContentGuard(RedisService redisService, InterviewSessionRepository sessions) {
      return new PaperContentGuard(redisService, sessions);
    }

    @Bean
    PaperRecognitionObjectService paperRecognitionObjectService(
        FileStorageService storage,
        ResumeRepository papers,
        PaperPageRepository pages,
        JdbcTemplate jdbc,
        TransactionalExecutor transactions) {
      return new PaperRecognitionObjectService(storage, papers, pages, jdbc, transactions);
    }

    @Bean
    PaperOptionTileWriteService paperOptionTileWriteService(
        PaperAssetRepository assets,
        ResumeRepository papers,
        FileStorageService storage,
        JdbcTemplate jdbc,
        TransactionalExecutor transactions) {
      return new PaperOptionTileWriteService(assets, papers, storage, jdbc, transactions);
    }

    @Bean
    PaperAssetService paperAssetService(
        PaperAssetRepository assets,
        FileStorageService storage,
        PaperRecognitionObjectService recognitionObjects,
        PaperOptionTileWriteService optionTiles) {
      return new PaperAssetService(assets, storage, null, recognitionObjects, optionTiles);
    }

    @Bean
    PaperRecognitionStateService paperRecognitionStateService(
        PaperPageRepository pages, ResumeRepository papers) {
      return new PaperRecognitionStateService(pages, papers);
    }

    @Bean
    PaperRecognitionPagePublishService paperRecognitionPagePublishService(
        ResumeRepository papers,
        PaperPageRepository pages,
        PaperAssetRepository assets,
        JdbcTemplate jdbc,
        PaperContentGuard contentGuard,
        ObjectMapper objectMapper) {
      return new PaperRecognitionPagePublishService(papers, pages, assets, jdbc, contentGuard, objectMapper);
    }

    @Bean
    PaperPageRecognitionProcessor paperPageRecognitionProcessor(
        PaperPageRepository pages,
        PaperRecognitionStateService stateService,
        PaperRecognitionPagePublishService pagePublisher,
        PaperAssetService assetService,
        BoundedExecutorFactory executorFactory,
        ObjectMapper objectMapper) {
      PaperRecognitionExecutorProperties props = new PaperRecognitionExecutorProperties();
      props.setPoolSize(1);
      BoundedExecutor executor = executorFactory.create("paper-recognition-pages-e2e", props);
      return new PaperPageRecognitionProcessor(
          pages, stateService, pagePublisher, assetService, executor, props, objectMapper);
    }

    @Bean
    LlmProviderRegistry llmProviderRegistry() {
      LlmProviderRegistry registry = mock(LlmProviderRegistry.class);
      org.mockito.Mockito.when(registry.getCurrentUserVisionProviderId()).thenReturn("test-vision");
      org.mockito.Mockito.when(registry.getCurrentUserVisionModelName()).thenReturn("test-vision-model");
      org.mockito.Mockito.when(registry.getDefaultVisionChatClient()).thenReturn(mock(ChatClient.class));
      return registry;
    }

    @Bean
    PaperPageVisionRecognizer paperPageVisionRecognizer(ObjectMapper objectMapper) throws IOException {
      return new PaperPageVisionRecognizer(
          null,
          new PaperRecognitionExecutorProperties(),
          new PageRecognitionValidator(),
          objectMapper,
          new org.springframework.core.io.DefaultResourceLoader()) {
        @Override
        public PageRecognition recognize(
            PaperPageEntity page, Integer pageCount, byte[] jpeg, ChatClient visionClient) {
          if (isFaultMode() && page.getPageNo() == 2) {
            signalFaultAndWaitForKill("linkB-page-2:" + page.getRecognitionAttemptId());
          }
          String stem = page.getPageNo() + ". 如图，求解图形面积并作答。";
          return new PageRecognition(
              page.getPageNo(),
              stem,
              List.of(new PageRecognition.PageLine(stem, new double[]{0.05, 0.05, 0.85, 0.12})),
              List.of(new PageRecognition.PageAsset(
                  "FIGURE", "STEM", stem, new double[]{0.15, 0.30, 0.50, 0.40}, null, null, List.of())),
              true,
              List.of(),
              null);
        }
      };
    }

    @Bean
    PaperRecognitionService paperRecognitionService(
        OwnerScope ownerScope,
        ResumeRepository papers,
        PaperPageRepository pages,
        FileStorageService storage,
        PaperAssetService assetService,
        PaperContentGuard contentGuard,
        LlmProviderRegistry llmProviderRegistry,
        PaperPageRecognitionProcessor processor,
        PaperRecognitionPagePublishService pagePublisher,
        PaperPageVisionRecognizer visionRecognizer,
        RedisService redisService,
        TransactionalExecutor transactions,
        ObjectMapper objectMapper) {
      return new PaperRecognitionService(
          ownerScope, papers, pages, storage, mock(FileHashService.class),
          new ContentTypeDetectionService(), null, new PageImageNormalizer(),
          new PaperTableRegionDetector(), new PaperFigureCropResolver(),
          new PaperVisualBlockResolver(), new PaperMissingStemAssetResolver(),
          new PaperLayoutAssetResolver(), new PageRecognitionValidator(), new PageTextMerger(),
          List.of(), assetService, null, null, null, contentGuard, null, llmProviderRegistry,
          processor, pagePublisher, visionRecognizer, null, null, null, null, redisService,
          transactions, new PaperUploadProperties(), objectMapper);
    }

    @Bean
    PaperRecognitionStreamConsumer paperRecognitionStreamConsumer(
        RedisService redisService,
        StreamWorkerRegistry registry,
        PaperRecognitionService recognitionService,
        ResumeRepository papers) {
      return new PaperRecognitionStreamConsumer(redisService, registry, recognitionService, papers);
    }
  }

  @Configuration
  static class LinkCConfig {

    @Bean
    PaperTextPageBootstrapper paperTextPageBootstrapper(
        ResumeRepository papers, PaperPageRepository pages) {
      return new PaperTextPageBootstrapper(papers, pages);
    }

    @Bean
    InterviewPersistenceService interviewPersistenceService(
        OwnerScope ownerScope,
        InterviewSessionRepository sessions,
        InterviewAnswerRepository answers,
        ObjectMapper objectMapper) {
      return new InterviewPersistenceService(
          ownerScope, sessions, answers, mock(PaperQueryPort.class), objectMapper);
    }

    @Bean
    ResumePersistenceService resumePersistenceService(
        ResumeRepository papers,
        ResumeAnalysisRepository analyses,
        ObjectMapper objectMapper,
        OwnerScope ownerScope,
        InterviewPersistenceService interviewPersistenceService) {
      return new ResumePersistenceService(
          papers, analyses, objectMapper, mock(ResumeMapper.class),
          mock(FileHashService.class), ownerScope, interviewPersistenceService);
    }

    @Bean
    PaperStructureService paperStructureService() {
      PaperStructureService service = mock(PaperStructureService.class);
      InterviewQuestionDTO question = sampleQuestion(0);
      PaperTree tree = PaperTree.fromFlatQuestions(List.of(question), "数据库");
      PaperStructureService.BuiltStructure built = new PaperStructureService.BuiltStructure(
          "mysql", tree, tree.flattenQuestions(), 5, List.of());
      org.mockito.Mockito.when(service.build(org.mockito.ArgumentMatchers.anyLong())).thenReturn(built);
      return service;
    }

    @Bean
    AnswerKeyPreparationService answerKeyPreparationService() {
      AnswerKeyPreparationService service = mock(AnswerKeyPreparationService.class);
      org.mockito.Mockito.when(service.prepare(
              org.mockito.ArgumentMatchers.anyLong(),
              org.mockito.ArgumentMatchers.any(),
              org.mockito.ArgumentMatchers.any()))
          .thenAnswer(invocation -> {
            PaperStructureService.BuiltStructure built = invocation.getArgument(1);
            Runnable heartbeat = invocation.getArgument(2);
            heartbeat.run();
            if (isFaultMode()) {
              signalFaultAndWaitForKill("linkC-answer-key");
            }
            return new AnswerKeyPreparationService.PreparedAnswerKeys(built, List.of());
          });
      return service;
    }

    @Bean
    PaperExtractionStreamConsumer paperExtractionStreamConsumer(
        RedisService redisService,
        StreamWorkerRegistry registry,
        PaperTextPageBootstrapper bootstrapper,
        ResumePersistenceService persistenceService,
        ResumeRepository papers,
        PaperStructureService structureService,
        AnswerKeyPreparationService answerKeyService) {
      return new PaperExtractionStreamConsumer(
          redisService, registry, bootstrapper, mock(PracticeSessionPort.class),
          persistenceService, papers, mock(ResumeParseService.class),
          structureService, answerKeyService);
    }
  }

  @Configuration
  static class LinkDConfig {

    @Bean
    InterviewPersistenceService interviewPersistenceService(
        OwnerScope ownerScope,
        InterviewSessionRepository sessions,
        InterviewAnswerRepository answers,
        ObjectMapper objectMapper) {
      return new InterviewPersistenceService(
          ownerScope, sessions, answers, mock(PaperQueryPort.class), objectMapper);
    }

    @Bean
    InterviewSessionCache interviewSessionCache(RedisService redisService, ObjectMapper objectMapper) {
      return new InterviewSessionCache(redisService, objectMapper);
    }

    @Bean
    InterviewQuestionService interviewQuestionService() {
      InterviewQuestionService service = mock(InterviewQuestionService.class);
      org.mockito.Mockito.when(service.generateQuestionsBySkill(
              org.mockito.ArgumentMatchers.any(),
              org.mockito.ArgumentMatchers.any(),
              org.mockito.ArgumentMatchers.any(),
              org.mockito.ArgumentMatchers.any(),
              org.mockito.ArgumentMatchers.anyInt(),
              org.mockito.ArgumentMatchers.anyList(),
              org.mockito.ArgumentMatchers.anyList(),
              org.mockito.ArgumentMatchers.any()))
          .thenAnswer(invocation -> {
            if (isFaultMode()) {
              signalFaultAndWaitForKill("linkD-question-gen");
            }
            return List.of(sampleQuestion(0));
          });
      return service;
    }

    @Bean
    SessionQuestionGenerationService sessionQuestionGenerationService(
        InterviewQuestionService questionService,
        InterviewPersistenceService persistenceService,
        InterviewSessionRepository sessions,
        InterviewSessionCache sessionCache,
        ObjectMapper objectMapper) {
      return new SessionQuestionGenerationService(
          questionService, persistenceService, sessions, sessionCache, objectMapper);
    }

    @Bean
    InterviewQuestionGenStreamConsumer interviewQuestionGenStreamConsumer(
        RedisService redisService,
        StreamWorkerRegistry registry,
        InterviewSessionRepository sessions,
        SessionQuestionGenerationService generationService) {
      return new InterviewQuestionGenStreamConsumer(redisService, registry, sessions, generationService);
    }
  }

  @Configuration
  static class LinkEConfig {

    @Bean
    InterviewPersistenceService interviewPersistenceService(
        OwnerScope ownerScope,
        InterviewSessionRepository sessions,
        InterviewAnswerRepository answers,
        ObjectMapper objectMapper) {
      return new InterviewPersistenceService(
          ownerScope, sessions, answers, mock(PaperQueryPort.class), objectMapper);
    }

    @Bean
    WrongQuestionBookService wrongQuestionBookService(
        WrongQuestionRepository repository,
        WrongQuestionBackfillRepository backfillRepository,
        WrongQuestionAttemptEventRepository attemptEventRepository,
        InterviewPersistenceService persistenceService,
        OwnerScope ownerScope,
        ObjectMapper objectMapper) {
      return new WrongQuestionBookService(
          repository, backfillRepository, attemptEventRepository, persistenceService,
          mock(InterviewSessionService.class), mock(QuizCatalogService.class),
          new QuizProperties(), ownerScope, objectMapper);
    }

    @Bean
    InterviewEvaluationFinishService interviewEvaluationFinishService(
        InterviewSessionRepository sessions,
        InterviewPersistenceService persistenceService,
        WrongQuestionBookService wrongQuestionBookService,
        WrongQuestionAttemptEventRepository attemptEventRepository) {
      return new InterviewEvaluationFinishService(
          sessions, persistenceService, wrongQuestionBookService, attemptEventRepository);
    }

    @Bean
    LlmProviderRegistry llmProviderRegistry() {
      LlmProviderRegistry registry = mock(LlmProviderRegistry.class);
      org.mockito.Mockito.when(registry.getChatClientOrDefault(org.mockito.ArgumentMatchers.any()))
          .thenReturn(mock(ChatClient.class));
      return registry;
    }

    @Bean
    AnswerEvaluationService answerEvaluationService() {
      AnswerEvaluationService service = mock(AnswerEvaluationService.class);
      org.mockito.Mockito.when(service.evaluateInterview(
              org.mockito.ArgumentMatchers.any(),
              org.mockito.ArgumentMatchers.anyString(),
              org.mockito.ArgumentMatchers.any(),
              org.mockito.ArgumentMatchers.anyList(),
              org.mockito.ArgumentMatchers.any()))
          .thenAnswer(invocation -> {
            String sessionId = invocation.getArgument(1);
            if (isFaultMode()) {
              signalFaultAndWaitForKill("linkE-evaluate:" + sessionId);
            }
            return new InterviewReportDTO(
                sessionId,
                1,
                0,
                5,
                0,
                List.of(new InterviewReportDTO.CategoryScore("数据库", 0, 1)),
                List.of(new InterviewReportDTO.QuestionEvaluation(
                    0,
                    "1. 下列关于事务隔离级别的说法正确的是？",
                    "数据库",
                    "B",
                    0,
                    "答案错误，应选 A。",
                    5,
                    0,
                    InterviewReportDTO.ScoreStatus.TEXT_MODEL,
                    false,
                    null,
                    null)),
                "需要加强事务知识。",
                List.of("作答及时"),
                List.of("复习隔离级别"),
                List.of(new InterviewReportDTO.ReferenceAnswer(
                    0, "1. 下列关于事务隔离级别的说法正确的是？", "A", List.of("可重复读"))));
          });
      return service;
    }

    @Bean
    EvaluateStreamConsumer evaluateStreamConsumer(
        RedisService redisService,
        StreamWorkerRegistry registry,
        InterviewSessionRepository sessions,
        AnswerEvaluationService evaluationService,
        InterviewPersistenceService persistenceService,
        ObjectMapper objectMapper,
        LlmProviderRegistry llmProviderRegistry,
        InterviewEvaluationFinishService finishService) {
      return new EvaluateStreamConsumer(
          redisService, registry, sessions, evaluationService, persistenceService,
          objectMapper, llmProviderRegistry, finishService);
    }
  }

  @Configuration
  static class LinkFConfig {

    @Bean
    VoiceEvaluateStreamProducer voiceEvaluateStreamProducer(
        RedisService redisService,
        TransactionalExecutor transactions) {
      return new VoiceEvaluateStreamProducer(redisService, null, transactions);
    }

    @Bean
    VoiceInterviewService voiceInterviewService(
        VoiceInterviewSessionRepository sessions,
        VoiceInterviewMessageRepository messages,
        VoiceInterviewEvaluationRepository evaluations,
        RedissonClient redissonClient,
        VoiceEvaluateStreamProducer producer) {
      return new VoiceInterviewService(
          sessions, messages, evaluations, redissonClient, new VoiceInterviewProperties(),
          producer, mock(LlmProviderRegistry.class));
    }

    @Bean
    VoiceEvaluationFinishService voiceEvaluationFinishService(
        VoiceInterviewSessionRepository sessions,
        VoiceEvaluationVersionRepository versions,
        ObjectMapper objectMapper) {
      return new VoiceEvaluationFinishService(sessions, versions, objectMapper);
    }

    @Bean
    UnifiedEvaluationService unifiedEvaluationService() {
      UnifiedEvaluationService service = mock(UnifiedEvaluationService.class);
      org.mockito.Mockito.when(service.evaluate(
              org.mockito.ArgumentMatchers.any(),
              org.mockito.ArgumentMatchers.anyString(),
              org.mockito.ArgumentMatchers.anyList(),
              org.mockito.ArgumentMatchers.any(),
              org.mockito.ArgumentMatchers.any()))
          .thenAnswer(invocation -> {
            String sessionId = invocation.getArgument(1);
            List<QaRecord> records = invocation.getArgument(2);
            if (isFaultMode()) {
              signalFaultAndWaitForKill("linkF-voice-evaluate:" + sessionId);
            }
            QaRecord first = records.getFirst();
            return new EvaluationReport(
                sessionId,
                records.size(),
                85,
                List.of(new EvaluationReport.CategoryScore(first.category(), 85, 1)),
                List.of(new EvaluationReport.QuestionEvaluation(
                    0, first.question(), first.category(), first.userAnswer(), 85, "表达清晰")),
                "本次语音面试整体表现良好。",
                List.of("思路清晰"),
                List.of("可补充边界案例"),
                List.of(new EvaluationReport.ReferenceAnswer(
                    0, first.question(), "标准参考要点", List.of("隔离级别"))));
          });
      return service;
    }

    @Bean
    VoiceInterviewEvaluationService voiceInterviewEvaluationService(
        UnifiedEvaluationService unifiedEvaluationService,
        VoiceInterviewEvaluationRepository evaluations,
        VoiceInterviewMessageRepository messages,
        VoiceInterviewSessionRepository sessions,
        ObjectMapper objectMapper,
        VoiceEvaluationVersionRepository versions,
        VoiceEvaluationFinishService finishService) {
      LlmProviderRegistry registry = mock(LlmProviderRegistry.class);
      org.mockito.Mockito.when(registry.getChatClientOrDefault(org.mockito.ArgumentMatchers.any()))
          .thenReturn(mock(ChatClient.class));
      InterviewSkillService skillService = mock(InterviewSkillService.class);
      org.mockito.Mockito.when(skillService.buildEvaluationReferenceSectionSafe(org.mockito.ArgumentMatchers.any()))
          .thenReturn("");
      return new VoiceInterviewEvaluationService(
          unifiedEvaluationService, registry, evaluations, messages, sessions,
          objectMapper, skillService, versions, finishService);
    }

    @Bean
    VoiceEvaluateStreamConsumer voiceEvaluateStreamConsumer(
        RedisService redisService,
        StreamWorkerRegistry registry,
        VoiceInterviewService voiceInterviewService,
        VoiceInterviewEvaluationService evaluationService) {
      return new VoiceEvaluateStreamConsumer(redisService, registry, voiceInterviewService, evaluationService);
    }
  }

  @Configuration
  static class LinkGConfig {

    @Bean
    QuestionGenerationStateService questionGenerationStateService(
        OwnerScope ownerScope,
        KnowledgeBaseRepository knowledgeBases,
        KnowledgeBaseQuestionRepository questions,
        ObjectMapper objectMapper) {
      return new QuestionGenerationStateService(ownerScope, knowledgeBases, questions, objectMapper);
    }

    @Bean
    QuestionGenStreamProducer questionGenStreamProducer(
        RedisService redisService, QuestionGenerationStateService stateService) {
      return new QuestionGenStreamProducer(redisService, stateService);
    }

    @Bean
    KnowledgeBaseQuestionGenerationService knowledgeBaseQuestionGenerationService(
        OwnerScope ownerScope,
        KnowledgeBaseRepository knowledgeBases,
        KnowledgeBaseQuestionRepository questions,
        QuestionGenerationStateService stateService,
        ObjectMapper objectMapper) {
      return new KnowledgeBaseQuestionGenerationService(
          ownerScope, knowledgeBases, questions, null, null, null, null, stateService, objectMapper) {
        @Override
        public void executeGeneration(Long kbId, String taskId, QuestionGenerationConfig config) {
          KnowledgeBaseEntity kb = knowledgeBases.findByIdOwned(kbId, ownerScope.effectiveOwnerId())
              .orElseThrow();
          if (!taskId.equals(kb.getQuestionGenTaskId())) {
            return;
          }
          if (isFaultMode()) {
            signalFaultAndWaitForKill("linkG-kb-question-gen:" + kbId);
          }
          KnowledgeBaseQuestionEntity added = new KnowledgeBaseQuestionEntity();
          added.setQuestion("新增题目");
          added.setType("技术概念");
          added.setCategory("数据库");
          added.setTopicSummary("事务隔离");
          added.setReferenceAnswer("可重复读");
          stateService.appendQuestionsAndComplete(kbId, taskId, List.of(added), 0);
        }
      };
    }

    @Bean
    QuestionGenStreamConsumer questionGenStreamConsumer(
        RedisService redisService,
        StreamWorkerRegistry registry,
        KnowledgeBaseQuestionGenerationService generationService,
        QuestionGenerationStateService stateService,
        QuestionGenStreamProducer producer) {
      return new QuestionGenStreamConsumer(redisService, registry, generationService, stateService, producer);
    }
  }

  @Configuration
  static class LinkHConfig {

    @Bean
    VectorRepository vectorRepository(JdbcTemplate jdbc) {
      return new VectorRepository(jdbc);
    }

    @Bean
    KnowledgeBasePersistenceService knowledgeBasePersistenceService(
        KnowledgeBaseRepository knowledgeBases,
        VectorRepository vectorRepository,
        OwnerScope ownerScope) {
      return new KnowledgeBasePersistenceService(
          knowledgeBases, vectorRepository, mock(KbCategoryService.class),
          ownerScope, mock(KnowledgeBaseAccessService.class));
    }

    @Bean
    VectorStore postgresFaultVectorStore(JdbcTemplate jdbc, ObjectMapper objectMapper) {
      return new VectorStore() {
        @Override
        public void add(List<Document> documents) {
          for (Document doc : documents) {
            jdbc.update(
                "INSERT INTO vector_store (id, content, metadata) VALUES (?::uuid, ?, ?::json)",
                UUID.randomUUID().toString(),
                doc.getText(),
                objectMapper.writeValueAsString(doc.getMetadata()));
          }
          if (isFaultMode()) {
            Object jobId = documents.isEmpty() ? null : documents.getFirst().getMetadata().get("kb_vector_job_id");
            signalFaultAndWaitForKill("linkH-vector-add:" + jobId);
          }
        }

        @Override
        public void delete(List<String> idList) {
        }

        @Override
        public void delete(Filter.Expression filterExpression) {
        }

        @Override
        public List<Document> similaritySearch(SearchRequest request) {
          return List.of();
        }
      };
    }

    @Bean
    KnowledgeBaseVectorService knowledgeBaseVectorService(
        VectorStore postgresFaultVectorStore,
        VectorRepository vectorRepository,
        TransactionalExecutor transactions,
        KnowledgeBasePersistenceService persistenceService) {
      return new KnowledgeBaseVectorService(
          postgresFaultVectorStore,
          vectorRepository,
          transactions,
          new KnowledgeBaseVectorProperties(),
          persistenceService,
          new KnowledgeBaseQueryProperties(),
          new MarkdownSectionParser(),
          new SectionChunker());
    }

    @Bean
    KnowledgeBaseParseService knowledgeBaseParseService(FileStorageService storage) {
      KnowledgeBaseContentExtractor extractor = new KnowledgeBaseContentExtractor(
          null, null, null, null, null, null) {
        @Override
        public String extractText(byte[] bytes, String filename) {
          return new String(bytes, StandardCharsets.UTF_8);
        }
      };
      return new KnowledgeBaseParseService(
          mock(DocumentParseService.class), new ContentTypeDetectionService(), storage, extractor);
    }

    @Bean
    VectorizeStreamConsumer vectorizeStreamConsumer(
        RedisService redisService,
        StreamWorkerRegistry registry,
        KnowledgeBaseVectorService vectorService,
        KnowledgeBaseRepository knowledgeBases,
        KnowledgeBaseParseService parseService) {
      return new VectorizeStreamConsumer(
          redisService, registry, vectorService, knowledgeBases, parseService,
          new VectorizeRecoveryProperties());
    }
  }
}

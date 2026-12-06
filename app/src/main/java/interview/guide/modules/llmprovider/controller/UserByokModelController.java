package interview.guide.modules.llmprovider.controller;

import interview.guide.common.annotation.RateLimit;
import interview.guide.common.result.Result;
import interview.guide.modules.auth.security.CurrentUserHolder;
import interview.guide.modules.llmprovider.dto.ProviderTestResult;
import interview.guide.modules.llmprovider.dto.UserByokModelDtos.TestUserModelRequest;
import interview.guide.modules.llmprovider.dto.UserByokModelDtos.UpsertUserModelRequest;
import interview.guide.modules.llmprovider.dto.UserByokModelDtos.UserByokModelsResponse;
import interview.guide.modules.llmprovider.dto.UserByokModelDtos.UserModelSlotDTO;
import interview.guide.modules.llmprovider.service.UserByokModelService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 用户自配模型 Key（BYOK）自助接口。
 *
 * <p>普通用户与管理员共用一套接口：用户身份一律从登录态取，绝不接受前端传 userId，
 * 避免越权改别人的 Key。
 */
@RestController
@RequestMapping("/api/user-models")
@PreAuthorize("isAuthenticated()")
@RequiredArgsConstructor
public class UserByokModelController {

  private final UserByokModelService service;

  @GetMapping
  @RateLimit(dimension = RateLimit.Dimension.USER, count = 30,
      interval = 60, timeUnit = RateLimit.TimeUnit.SECONDS)
  public Result<UserByokModelsResponse> getMyModels() {
    return Result.success(service.getMyModels(CurrentUserHolder.currentUserId()));
  }

  @PutMapping("/{modality}")
  @RateLimit(dimension = RateLimit.Dimension.USER, count = 15,
      interval = 60, timeUnit = RateLimit.TimeUnit.SECONDS)
  public Result<UserModelSlotDTO> upsertMyModel(
      @PathVariable String modality,
      @RequestBody @Valid UpsertUserModelRequest request) {
    return Result.success(service.upsertMyModel(
        CurrentUserHolder.currentUserId(), modality, request));
  }

  @DeleteMapping("/{modality}")
  @RateLimit(dimension = RateLimit.Dimension.USER, count = 15,
      interval = 60, timeUnit = RateLimit.TimeUnit.SECONDS)
  public Result<Void> deleteMyModel(@PathVariable String modality) {
    service.deleteMyModel(CurrentUserHolder.currentUserId(), modality);
    return Result.success();
  }

  @PostMapping("/{modality}/test")
  @RateLimit(dimension = RateLimit.Dimension.USER, count = 10,
      interval = 60, timeUnit = RateLimit.TimeUnit.SECONDS)
  public Result<ProviderTestResult> testMyModel(
      @PathVariable String modality,
      @RequestBody(required = false) TestUserModelRequest request) {
    return Result.success(
        service.testMyModel(CurrentUserHolder.currentUserId(), modality, request));
  }
}

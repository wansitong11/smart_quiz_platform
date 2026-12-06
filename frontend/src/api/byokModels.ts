import request from './request';
import type { ProviderTestResult } from '../types/llmProvider';
import type {
  ByokModality,
  PlatformFallbackConfig,
  TestUserModelRequest,
  UpsertUserModelRequest,
  UserByokModelsResponse,
  UserModelSlot,
} from '../types/byokModels';

/** 用户自配模型 Key（BYOK）自助接口 */
export const byokModelsApi = {
  getMyModels: () => request.get<UserByokModelsResponse>('/api/user-models'),

  upsertMyModel: (modality: ByokModality, data: UpsertUserModelRequest) =>
    request.put<UserModelSlot>(`/api/user-models/${modality}`, data),

  deleteMyModel: (modality: ByokModality) =>
    request.delete<void>(`/api/user-models/${modality}`),

  testMyModel: (modality: ByokModality, data?: TestUserModelRequest) =>
    request.post<ProviderTestResult>(`/api/user-models/${modality}/test`, data ?? {}),

  getPlatformFallback: () =>
    request.get<PlatformFallbackConfig>('/api/llm-provider/platform-fallback'),

  updatePlatformFallback: (allowPlatformFallback: boolean) =>
    request.put<PlatformFallbackConfig>('/api/llm-provider/platform-fallback', {
      allowPlatformFallback,
    }),
};

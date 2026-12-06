export type ByokModality = 'TEXT' | 'VISION';

/** 厂商下拉里的单个可选模型 */
export interface VendorModelOption {
  id: string;
  label: string;
}

/** 厂商预设：baseUrl 由服务端固定，前端只读展示 */
export interface VendorPreset {
  code: string;
  name: string;
  baseUrl: string;
  supportsText: boolean;
  supportsVision: boolean;
  textModels: VendorModelOption[];
  visionModels: VendorModelOption[];
}

/** 单个模态槽位的展示态，只回脱敏 Key */
export interface UserModelSlot {
  modality: ByokModality;
  vendorCode: string | null;
  vendorName: string | null;
  modelName: string | null;
  maskedApiKey: string | null;
  configured: boolean;
  enabled: boolean;
  updatedAt: string | null;
}

export interface UserByokModelsResponse {
  allowPlatformFallback: boolean;
  vendors: VendorPreset[];
  text: UserModelSlot;
  vision: UserModelSlot;
}

/** apiKey 留空表示沿用已加密保存的 Key（仅改模型名或启停开关） */
export interface UpsertUserModelRequest {
  vendorCode: string;
  modelName: string;
  apiKey?: string;
  reuseTextKey?: boolean;
  enabled?: boolean;
}

/** 全部留空表示直接测试当前已保存的配置 */
export interface TestUserModelRequest {
  vendorCode?: string;
  modelName?: string;
  apiKey?: string;
  reuseTextKey?: boolean;
}

export interface PlatformFallbackConfig {
  allowPlatformFallback: boolean;
}

/** 页面上正在编辑的槽位草稿，与已保存态分开存放 */
export interface ByokSlotDraft {
  vendorCode: string;
  modelName: string;
  apiKey: string;
  reuseTextKey: boolean;
  enabled: boolean;
}

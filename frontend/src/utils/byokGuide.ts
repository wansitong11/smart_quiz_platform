import type {
  ByokModality,
  ByokSlotDraft,
  TestUserModelRequest,
  UpsertUserModelRequest,
  UserModelSlot,
} from '../types/byokModels.ts';

/**
 * 用户自配模型 Key（BYOK）的全局引导事件与纯逻辑。
 *
 * 这里刻意只保留纯 TypeScript：不引 axios、不碰 window/document，
 * 让 `node --test` 可以直接跑单测，也让任何模块都能安全导入。
 */

/** 需要弹出「去配置我的模型」引导的业务错误码 */
export const BYOK_GUIDE_CODES = new Set<number>([7006, 7008]);

export type ByokGuideCode = 7006 | 7008;

export interface ByokGuideEvent {
  code: ByokGuideCode;
  message: string;
}

export type {
  ByokModality,
  ByokSlotDraft,
  TestUserModelRequest,
  UpsertUserModelRequest,
  UserModelSlot,
};

type GuideListener = (event: ByokGuideEvent) => void;
type VoidListener = () => void;

const guideListeners = new Set<GuideListener>();
const configChangedListeners = new Set<VoidListener>();

/** 判断任意业务码是否属于 BYOK 引导码 */
export function isByokGuideCode(code: unknown): code is ByokGuideCode {
  return typeof code === 'number' && BYOK_GUIDE_CODES.has(code);
}

/** 请求层发现 7006/7008 时广播，由布局层决定是否弹窗 */
export function emitByokGuide(event: ByokGuideEvent): void {
  guideListeners.forEach((listener) => listener(event));
}

export function onByokGuide(listener: GuideListener): () => void {
  guideListeners.add(listener);
  return () => guideListeners.delete(listener);
}

/** 保存/清空自配模型后广播，让侧边栏立即重算额度与徽章 */
export function emitByokConfigChanged(): void {
  configChangedListeners.forEach((listener) => listener());
}

export function onByokConfigChanged(listener: VoidListener): () => void {
  configChangedListeners.add(listener);
  return () => configChangedListeners.delete(listener);
}

/** 把引导码翻成给用户看的标题与说明 */
export function buildByokGuidePrompt(event: ByokGuideEvent): {
  title: string;
  description: string;
  detail?: string;
} {
  const detail = event.message.trim();
  if (event.code === 7006) {
    return {
      title: '本月免费体验额度已用完',
      description: '你可以前往「设置 → 我的模型」配置个人 API Key，'
        + '保存后继续使用文字分析与识图功能，不再受平台免费体验额度限制。',
      ...(detail ? { detail } : {}),
    };
  }
  return {
    title: '请先配置个人模型 Key',
    description: '平台当前已关闭免费体验兜底，需先在「设置 → 我的模型」配置个人 API Key，'
      + '才可使用 AI 文字与识图能力。',
    ...(detail ? { detail } : {}),
  };
}

/** 已保存过同厂商文字配置，识图才允许复用它的 Key */
export function canReuseTextKey(textSlot: UserModelSlot | null | undefined): boolean {
  return Boolean(textSlot?.configured && textSlot.vendorCode);
}

/**
 * 保存前的表单校验，返回首个错误提示；通过时返回 null。
 *
 * 后端规则：切换厂商必须带新 Key；同厂商只改模型名或启停时可以留空 Key。
 */
export function validateSlotDraft(
  modality: ByokModality,
  draft: ByokSlotDraft,
  savedSlot: UserModelSlot | null | undefined,
  textSlot: UserModelSlot | null | undefined,
): string | null {
  if (modality === 'VISION' && draft.reuseTextKey) {
    if (!canReuseTextKey(textSlot)) {
      return '请先保存文字模型配置后再复用其 API Key';
    }
    if (!draft.modelName.trim()) {
      return '请选择或输入识图模型名称';
    }
    return null;
  }

  if (!draft.vendorCode.trim()) {
    return '请选择模型厂商';
  }
  if (!draft.modelName.trim()) {
    return '请选择或输入模型名称';
  }
  const sameVendorAsSaved = Boolean(savedSlot?.configured && savedSlot.vendorCode === draft.vendorCode);
  if (!sameVendorAsSaved && !draft.apiKey.trim()) {
    return '请填写 API Key';
  }
  return null;
}

/** 复用模式锁定文字厂商；否则按草稿厂商构造，空 Key 不下发 */
export function buildUpsertRequest(
  modality: ByokModality,
  draft: ByokSlotDraft,
  textSlot: UserModelSlot | null | undefined,
): UpsertUserModelRequest {
  if (modality === 'VISION' && draft.reuseTextKey && textSlot?.vendorCode) {
    return {
      vendorCode: textSlot.vendorCode,
      modelName: draft.modelName.trim(),
      reuseTextKey: true,
      enabled: draft.enabled,
    };
  }

  const request: UpsertUserModelRequest = {
    vendorCode: draft.vendorCode.trim(),
    modelName: draft.modelName.trim(),
    enabled: draft.enabled,
  };
  const apiKey = draft.apiKey.trim();
  if (apiKey) {
    request.apiKey = apiKey;
  }
  if (modality === 'VISION') {
    request.reuseTextKey = false;
  }
  return request;
}

/** 测试载荷与保存载荷同源，但不带 enabled 开关 */
export function buildTestRequest(
  modality: ByokModality,
  draft: ByokSlotDraft,
  textSlot: UserModelSlot | null | undefined,
): TestUserModelRequest {
  if (modality === 'VISION' && draft.reuseTextKey && textSlot?.vendorCode) {
    return {
      vendorCode: textSlot.vendorCode,
      modelName: draft.modelName.trim(),
      reuseTextKey: true,
    };
  }

  const request: TestUserModelRequest = {
    vendorCode: draft.vendorCode.trim(),
    modelName: draft.modelName.trim(),
  };
  const apiKey = draft.apiKey.trim();
  if (apiKey) {
    request.apiKey = apiKey;
  }
  if (modality === 'VISION') {
    request.reuseTextKey = false;
  }
  return request;
}

export type ByokBadgeTone = 'emerald' | 'slate' | 'amber';

/** 卡片头部的槽位状态徽章 */
export function getSlotStatusBadge(
  slot: UserModelSlot,
  allowPlatformFallback: boolean,
): { label: string; tone: ByokBadgeTone } {
  if (slot.configured && slot.enabled) {
    return { label: '正在使用我的 Key', tone: 'emerald' };
  }
  if (slot.configured) {
    return {
      label: allowPlatformFallback ? '已停用（回退平台）' : '已停用（不可用）',
      tone: allowPlatformFallback ? 'slate' : 'amber',
    };
  }
  return allowPlatformFallback
    ? { label: '未配置（使用平台体验）', tone: 'slate' }
    : { label: '未配置（需配置后使用）', tone: 'amber' };
}

/** 侧边栏底部紧凑徽章；普通默认状态不展示 */
export function getSidebarByokBadge(
  quota: {
    unlimited: boolean;
    usingByokText?: boolean;
    usingByokVision?: boolean;
    allowPlatformFallback?: boolean;
  } | null,
): { label: string; tone: 'emerald' | 'amber' } | null {
  if (!quota) {
    return null;
  }
  if (quota.usingByokText && quota.usingByokVision) {
    return { label: '自有 Key · 文字/识图', tone: 'emerald' };
  }
  if (quota.usingByokText) {
    return { label: '自有 Key · 文字', tone: 'emerald' };
  }
  if (quota.usingByokVision) {
    return { label: '自有 Key · 识图', tone: 'emerald' };
  }
  if (!quota.unlimited && quota.allowPlatformFallback === false) {
    return { label: '需配置自有 Key', tone: 'amber' };
  }
  return null;
}

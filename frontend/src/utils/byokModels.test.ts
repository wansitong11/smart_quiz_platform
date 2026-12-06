import assert from 'node:assert/strict';
import test from 'node:test';

import {
  BYOK_GUIDE_CODES,
  buildByokGuidePrompt,
  buildTestRequest,
  buildUpsertRequest,
  canReuseTextKey,
  emitByokConfigChanged,
  emitByokGuide,
  getSidebarByokBadge,
  getSlotStatusBadge,
  isByokGuideCode,
  onByokConfigChanged,
  onByokGuide,
  validateSlotDraft,
  type ByokSlotDraft,
  type ByokGuideEvent,
  type UserModelSlot,
} from './byokGuide.ts';

const draft = (overrides: Partial<ByokSlotDraft> = {}): ByokSlotDraft => ({
  vendorCode: '',
  modelName: '',
  apiKey: '',
  reuseTextKey: false,
  enabled: true,
  ...overrides,
});

const slot = (overrides: Partial<UserModelSlot> = {}): UserModelSlot => ({
  modality: 'TEXT',
  vendorCode: null,
  vendorName: null,
  modelName: null,
  maskedApiKey: null,
  configured: false,
  enabled: false,
  updatedAt: null,
  ...overrides,
});

const configuredTextSlot = slot({
  vendorCode: 'dashscope',
  vendorName: '阿里云百炼',
  modelName: 'qwen3.6-flash',
  maskedApiKey: 'sk-****3f2',
  configured: true,
  enabled: true,
});

test('引导码只识别 7006 与 7008', () => {
  assert.deepEqual([...BYOK_GUIDE_CODES], [7006, 7008]);
  assert.equal(isByokGuideCode(7006), true);
  assert.equal(isByokGuideCode(7008), true);
  assert.equal(isByokGuideCode(200), false);
  assert.equal(isByokGuideCode(12002), false);
  assert.equal(isByokGuideCode('7006'), false);
  assert.equal(isByokGuideCode(undefined), false);
});

test('引导文案按错误码区分额度用完与关闭兜底', () => {
  const quotaExceeded: ByokGuideEvent = { code: 7006, message: '本月免费额度已用尽' };
  const quotaPrompt = buildByokGuidePrompt(quotaExceeded);
  assert.equal(quotaPrompt.title, '本月免费体验额度已用完');
  assert.match(quotaPrompt.description, /设置 → 我的模型/);
  assert.equal(quotaPrompt.detail, '本月免费额度已用尽');

  const byokRequired: ByokGuideEvent = { code: 7008, message: '   ' };
  const fallbackPrompt = buildByokGuidePrompt(byokRequired);
  assert.equal(fallbackPrompt.title, '请先配置个人模型 Key');
  assert.match(fallbackPrompt.description, /关闭免费体验兜底/);
  assert.equal(fallbackPrompt.detail, undefined);
});

test('引导事件与配置变更事件支持订阅和取消订阅', () => {
  const events: ByokGuideEvent[] = [];
  let configChangedCount = 0;

  const unsubscribeGuide = onByokGuide(event => events.push(event));
  const unsubscribeConfig = onByokConfigChanged(() => {
    configChangedCount += 1;
  });

  emitByokGuide({ code: 7008, message: '未配置自有 Key' });
  emitByokConfigChanged();
  assert.equal(events.length, 1);
  assert.equal(events[0]?.code, 7008);
  assert.equal(configChangedCount, 1);

  unsubscribeGuide();
  unsubscribeConfig();
  emitByokGuide({ code: 7006, message: '额度已用完' });
  emitByokConfigChanged();
  assert.equal(events.length, 1);
  assert.equal(configChangedCount, 1);
});

test('只有已保存文字 Key 才允许识图复用', () => {
  assert.equal(canReuseTextKey(null), false);
  assert.equal(canReuseTextKey(undefined), false);
  assert.equal(canReuseTextKey(slot()), false);
  assert.equal(canReuseTextKey(slot({ configured: true })), false);
  assert.equal(canReuseTextKey(configuredTextSlot), true);
});

test('普通保存要求厂商与模型名，换厂商必须带新 Key', () => {
  const saved = configuredTextSlot;

  assert.equal(
    validateSlotDraft('TEXT', draft({ vendorCode: '  ' }), null, null),
    '请选择模型厂商',
  );
  assert.equal(
    validateSlotDraft('TEXT', draft({ vendorCode: 'dashscope' }), null, null),
    '请选择或输入模型名称',
  );
  assert.equal(
    validateSlotDraft('TEXT', draft({ vendorCode: 'dashscope', modelName: 'qwen3.6-flash' }), null, null),
    '请填写 API Key',
  );
  assert.equal(
    validateSlotDraft(
      'TEXT',
      draft({ vendorCode: 'dashscope', modelName: 'qwen3.6-flash', apiKey: '  ' }),
      saved,
      saved,
    ),
    null,
  );
  assert.equal(
    validateSlotDraft(
      'TEXT',
      draft({ vendorCode: 'deepseek', modelName: 'deepseek-v4-pro', apiKey: 'sk-new' }),
      saved,
      saved,
    ),
    null,
  );
  assert.equal(
    validateSlotDraft(
      'TEXT',
      draft({ vendorCode: 'deepseek', modelName: 'deepseek-v4-pro' }),
      saved,
      saved,
    ),
    '请填写 API Key',
  );
});

test('识图复用模式拦截未配文字模型并仍要求模型名', () => {
  const reuseDraft = draft({ vendorCode: 'dashscope', modelName: 'glm-4.6v-flash', reuseTextKey: true });

  assert.equal(validateSlotDraft('VISION', reuseDraft, null, null), '请先保存文字模型配置后再复用其 API Key');
  assert.equal(
    validateSlotDraft('VISION', draft({ reuseTextKey: true }), null, configuredTextSlot),
    '请选择或输入识图模型名称',
  );
  assert.equal(validateSlotDraft('VISION', reuseDraft, null, configuredTextSlot), null);
  assert.equal(
    validateSlotDraft('VISION', draft({ vendorCode: 'glm', modelName: 'glm-4v-flash' }), null, configuredTextSlot),
    '请填写 API Key',
  );
});

test('保存载荷在复用模式锁定文字厂商且不带空 Key', () => {
  const reusePayload = buildUpsertRequest(
    'VISION',
    draft({ vendorCode: 'glm', modelName: ' glm-4.6v-flash ', reuseTextKey: true, enabled: false }),
    configuredTextSlot,
  );
  assert.deepEqual(reusePayload, {
    vendorCode: 'dashscope',
    modelName: 'glm-4.6v-flash',
    reuseTextKey: true,
    enabled: false,
  });

  const plainPayload = buildUpsertRequest(
    'TEXT',
    draft({ vendorCode: ' dashscope ', modelName: ' qwen3.6-flash ', apiKey: '  sk-live  ' }),
    configuredTextSlot,
  );
  assert.deepEqual(plainPayload, {
    vendorCode: 'dashscope',
    modelName: 'qwen3.6-flash',
    apiKey: 'sk-live',
    enabled: true,
  });

  const sameVendorPayload = buildUpsertRequest(
    'TEXT',
    draft({ vendorCode: 'dashscope', modelName: 'qwen3.5-plus' }),
    configuredTextSlot,
  );
  assert.deepEqual(sameVendorPayload, {
    vendorCode: 'dashscope',
    modelName: 'qwen3.5-plus',
    enabled: true,
  });

  const visionPayload = buildUpsertRequest(
    'VISION',
    draft({ vendorCode: 'glm', modelName: 'glm-4v-flash', apiKey: 'sk-glm' }),
    configuredTextSlot,
  );
  assert.deepEqual(visionPayload, {
    vendorCode: 'glm',
    modelName: 'glm-4v-flash',
    apiKey: 'sk-glm',
    reuseTextKey: false,
    enabled: true,
  });
});

test('测试载荷与保存同源但不携带 enabled', () => {
  const reuseTest = buildTestRequest(
    'VISION',
    draft({ vendorCode: 'glm', modelName: 'glm-4.6v-flash', reuseTextKey: true }),
    configuredTextSlot,
  );
  assert.deepEqual(reuseTest, {
    vendorCode: 'dashscope',
    modelName: 'glm-4.6v-flash',
    reuseTextKey: true,
  });

  const plainTest = buildTestRequest(
    'TEXT',
    draft({ vendorCode: 'deepseek', modelName: 'deepseek-v4-pro', apiKey: 'sk-new' }),
    configuredTextSlot,
  );
  assert.deepEqual(plainTest, {
    vendorCode: 'deepseek',
    modelName: 'deepseek-v4-pro',
    apiKey: 'sk-new',
  });
  assert.equal('enabled' in plainTest, false);
});

test('槽位徽章覆盖已配置启用、停用与未配置组合', () => {
  assert.deepEqual(getSlotStatusBadge(configuredTextSlot, true), {
    label: '正在使用我的 Key',
    tone: 'emerald',
  });
  assert.deepEqual(getSlotStatusBadge(slot({ ...configuredTextSlot, enabled: false }), true), {
    label: '已停用（回退平台）',
    tone: 'slate',
  });
  assert.deepEqual(getSlotStatusBadge(slot({ ...configuredTextSlot, enabled: false }), false), {
    label: '已停用（不可用）',
    tone: 'amber',
  });
  assert.deepEqual(getSlotStatusBadge(slot(), true), {
    label: '未配置（使用平台体验）',
    tone: 'slate',
  });
  assert.deepEqual(getSlotStatusBadge(slot(), false), {
    label: '未配置（需配置后使用）',
    tone: 'amber',
  });
});

test('侧边栏徽章区分双模态、单模态与需配 Key 提示', () => {
  assert.equal(getSidebarByokBadge(null), null);
  assert.equal(getSidebarByokBadge({ unlimited: true }), null);
  assert.deepEqual(getSidebarByokBadge({
    unlimited: false,
    usingByokText: true,
    usingByokVision: true,
  }), { label: '自有 Key · 文字/识图', tone: 'emerald' });
  assert.deepEqual(getSidebarByokBadge({ unlimited: false, usingByokText: true }), {
    label: '自有 Key · 文字',
    tone: 'emerald',
  });
  assert.deepEqual(getSidebarByokBadge({ unlimited: true, usingByokVision: true }), {
    label: '自有 Key · 识图',
    tone: 'emerald',
  });
  assert.deepEqual(getSidebarByokBadge({
    unlimited: false,
    allowPlatformFallback: false,
  }), { label: '需配置自有 Key', tone: 'amber' });
  assert.equal(getSidebarByokBadge({ unlimited: false, allowPlatformFallback: true }), null);
});

import { useCallback, useEffect, useState } from 'react';
import { AnimatePresence, motion } from 'framer-motion';
import {
  Camera, CheckCircle, Eye, EyeOff, KeyRound, Loader2, MessageSquareCode, RefreshCw, Trash2, XCircle,
} from 'lucide-react';
import { byokModelsApi } from '../../api/byokModels';
import ConfirmDialog from '../../components/ConfirmDialog';
import type { ProviderTestResult } from '../../types/llmProvider';
import type {
  ByokModality, ByokSlotDraft, UserModelSlot, UserByokModelsResponse, VendorPreset,
} from '../../types/byokModels';
import {
  buildTestRequest, buildUpsertRequest, canReuseTextKey, emitByokConfigChanged, getSlotStatusBadge,
  validateSlotDraft, type ByokBadgeTone,
} from '../../utils/byokGuide';

/** 推荐模型下拉里代表「手写模型 ID」的哨兵值 */
const CUSTOM_MODEL_VALUE = '__custom__';

const TONE_CLASS: Record<ByokBadgeTone, string> = {
  emerald: 'bg-emerald-50 text-emerald-600 dark:bg-emerald-900/30 dark:text-emerald-300',
  slate: 'bg-slate-100 text-slate-600 dark:bg-slate-700/60 dark:text-slate-300',
  amber: 'bg-amber-50 text-amber-600 dark:bg-amber-900/30 dark:text-amber-300',
};

const LABEL_CLASS = 'mb-1.5 block text-sm font-medium text-slate-700 dark:text-slate-300';

const INPUT_CLASS = 'w-full rounded-xl border border-slate-200 dark:border-slate-600 '
  + 'bg-white dark:bg-slate-700 px-4 py-2.5 text-sm text-slate-900 dark:text-white '
  + 'placeholder:text-slate-400 focus:outline-none focus:ring-2 focus:ring-primary-500/50 '
  + 'focus:border-primary-400 transition-shadow disabled:cursor-not-allowed disabled:opacity-60';

const SWITCH_CLASS = 'relative h-6 w-11 shrink-0 rounded-full transition-colors '
  + 'disabled:cursor-not-allowed disabled:opacity-50';

const SECONDARY_BUTTON_CLASS = 'inline-flex h-9 items-center gap-1.5 rounded-xl border '
  + 'border-slate-200 px-3.5 text-xs font-medium text-slate-600 transition-colors '
  + 'hover:bg-slate-50 disabled:cursor-not-allowed disabled:opacity-50 '
  + 'dark:border-slate-600 dark:text-slate-300 dark:hover:bg-slate-700';

const PRIMARY_BUTTON_CLASS = 'inline-flex h-9 items-center gap-1.5 rounded-xl '
  + 'bg-gradient-to-r from-primary-500 to-primary-600 px-4 text-xs font-semibold text-white '
  + 'shadow-lg shadow-primary-500/25 transition-all hover:from-primary-600 hover:to-primary-700 '
  + 'disabled:cursor-not-allowed disabled:opacity-50';

const DANGER_BUTTON_CLASS = 'inline-flex h-9 items-center gap-1.5 rounded-xl border '
  + 'border-rose-200 px-3.5 text-xs font-medium text-rose-600 transition-colors '
  + 'hover:bg-rose-50 disabled:cursor-not-allowed disabled:opacity-50 '
  + 'dark:border-rose-900/50 dark:hover:bg-rose-900/20';

const SAFETY_NOTES = [
  'API Key 仅用于转发你的模型请求，服务端加密保存且绝不回传明文，可随时在此停用或清空。',
  '建议在模型厂商控制台单独创建带月度限额的子 Key，并仅保留需要使用的额度。',
  '知识库向量化仍由平台统一提供，个人配置仅作用于「文字模型」与「识图模型」。',
];

const MODALITY_META: Record<ByokModality, { title: string; description: string }> = {
  TEXT: { title: '文字模型', description: '题目生成、答案分析与问答使用' },
  VISION: { title: '识图模型', description: '扫描件与拍照试卷的逐页识别使用' },
};

/** 启用/停用开关，与 SettingsPage 的兜底开关共用一套视觉 */
function ToggleSwitch({ checked, label, onToggle, disabled = false }: {
  checked: boolean;
  label: string;
  onToggle: () => void;
  disabled?: boolean;
}) {
  return (
    <button
      type="button"
      role="switch"
      aria-checked={checked}
      aria-label={label}
      disabled={disabled}
      onClick={onToggle}
      className={`${SWITCH_CLASS} ${checked ? 'bg-primary-500' : 'bg-slate-300 dark:bg-slate-600'}`}
    >
      <span className={`absolute top-0.5 h-5 w-5 rounded-full bg-white shadow transition-all ${
        checked ? 'left-[22px]' : 'left-0.5'
      }`} />
    </button>
  );
}

/** 带标题的表单字段容器，避免每张卡片重复三遍标签样式 */
function Field({ label, hint, children }: {
  label: string;
  hint?: string;
  children: React.ReactNode;
}) {
  return (
    <div>
      <label className={LABEL_CLASS}>
        {label}
        {hint && <span className="ml-1 font-normal text-slate-400">（{hint}）</span>}
      </label>
      {children}
    </div>
  );
}

function supportedVendors(vendors: VendorPreset[], modality: ByokModality): VendorPreset[] {
  return vendors.filter(vendor => (modality === 'VISION' ? vendor.supportsVision : vendor.supportsText));
}

function recommendedModels(vendor: VendorPreset | undefined, modality: ByokModality) {
  if (!vendor) {
    return [];
  }
  return modality === 'VISION' ? vendor.visionModels : vendor.textModels;
}

function draftFromSlot(slot: UserModelSlot): ByokSlotDraft {
  return {
    vendorCode: slot.vendorCode ?? '',
    modelName: slot.modelName ?? '',
    apiKey: '',
    reuseTextKey: false,
    enabled: slot.configured ? slot.enabled : true,
  };
}

function draftsFromResponse(response: UserByokModelsResponse): Record<ByokModality, ByokSlotDraft> {
  return { TEXT: draftFromSlot(response.text), VISION: draftFromSlot(response.vision) };
}

interface SlotCardProps {
  modality: ByokModality;
  vendors: VendorPreset[];
  slot: UserModelSlot;
  textSlot: UserModelSlot;
  allowPlatformFallback: boolean;
  draft: ByokSlotDraft;
  onDraftChange: (modality: ByokModality, patch: Partial<ByokSlotDraft>) => void;
  onVendorChange: (modality: ByokModality, vendorCode: string) => void;
  onSaved: (message: string) => void;
  onCleared: () => void;
}

function SlotCard({
  modality, vendors, slot, textSlot, allowPlatformFallback, draft,
  onDraftChange, onVendorChange, onSaved, onCleared,
}: SlotCardProps) {
  const [showKey, setShowKey] = useState(false);
  const [testing, setTesting] = useState(false);
  const [saving, setSaving] = useState(false);
  const [testResult, setTestResult] = useState<ProviderTestResult | null>(null);
  const [confirmClear, setConfirmClear] = useState(false);
  const [clearing, setClearing] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const meta = MODALITY_META[modality];
  const badge = getSlotStatusBadge(slot, allowPlatformFallback);
  const Icon = modality === 'VISION' ? Camera : MessageSquareCode;
  const isReuseMode = modality === 'VISION' && draft.reuseTextKey;
  const reuseAvailable = canReuseTextKey(textSlot);
  const currentVendor = vendors.find(vendor => vendor.code === draft.vendorCode);
  const models = recommendedModels(currentVendor, modality);
  const isCustomModel = Boolean(draft.modelName)
    && !models.some(model => model.id === draft.modelName);

  // 切换厂商或已保存槽位变化时清掉上一轮的测试与错误反馈，避免串台
  useEffect(() => {
    setTestResult(null);
    setError(null);
  }, [draft.vendorCode, draft.modelName]);

  const handleReuseToggle = (checked: boolean) => {
    if (checked) {
      // 厂商已对齐且模型名已填时保留用户手选的模型，否则切到该厂商首个推荐识图模型
      const textVendor = vendors.find(vendor => vendor.code === textSlot.vendorCode);
      const firstVisionModel = recommendedModels(textVendor, 'VISION')[0]?.id ?? '';
      const vendorAligned = draft.vendorCode === textSlot.vendorCode;
      onDraftChange(modality, {
        reuseTextKey: true,
        vendorCode: textSlot.vendorCode ?? '',
        apiKey: '',
        ...(!vendorAligned || !draft.modelName.trim() ? { modelName: firstVisionModel } : {}),
      });
      return;
    }
    // 退出复用要连同模型名一起退回已保存态，避免残留复用厂商的模型名
    onDraftChange(modality, {
      reuseTextKey: false,
      vendorCode: slot.vendorCode ?? '',
      modelName: slot.vendorCode ? (slot.modelName ?? '') : '',
    });
  };

  const handleTest = async () => {
    const validationError = validateSlotDraft(modality, draft, slot, textSlot);
    if (validationError) {
      setError(validationError);
      setTestResult(null);
      return;
    }
    setTesting(true);
    setError(null);
    setTestResult(null);
    try {
      const result = await byokModelsApi.testMyModel(
        modality, buildTestRequest(modality, draft, textSlot),
      );
      setTestResult(result);
    } catch (err) {
      setTestResult({
        success: false,
        message: err instanceof Error ? err.message : '连接测试失败',
        model: draft.modelName,
      });
    } finally {
      setTesting(false);
    }
  };

  const handleSave = async () => {
    const validationError = validateSlotDraft(modality, draft, slot, textSlot);
    if (validationError) {
      setError(validationError);
      return;
    }
    setSaving(true);
    setError(null);
    try {
      await byokModelsApi.upsertMyModel(
        modality, buildUpsertRequest(modality, draft, textSlot),
      );
      onSaved(`${meta.title}配置已保存`);
    } catch (err) {
      setError(err instanceof Error ? err.message : '保存失败');
    } finally {
      setSaving(false);
    }
  };

  const handleClear = async () => {
    setClearing(true);
    setError(null);
    try {
      await byokModelsApi.deleteMyModel(modality);
      setConfirmClear(false);
      onCleared();
    } catch (err) {
      setError(err instanceof Error ? err.message : '清空失败');
      setConfirmClear(false);
    } finally {
      setClearing(false);
    }
  };

  // 同厂商未启用复用时留空即沿用原 Key；换厂商或未配置过则必须重填
  const reuseSavedKey = slot.configured && draft.vendorCode === slot.vendorCode;
  const apiKeyPlaceholder = isReuseMode
    ? '将直接复用当前已保存的文字模型 Key'
    : (reuseSavedKey
      ? `已保存 (${slot.maskedApiKey ?? ''})，留空沿用原 Key`
      : '请输入 API Key');

  return (
    <section className="flex h-full flex-col rounded-2xl border border-slate-200 bg-white p-6 shadow-sm dark:border-slate-700 dark:bg-slate-800">
      <header className="flex items-start justify-between gap-3">
        <div className="flex items-start gap-3">
          <span className="flex h-10 w-10 shrink-0 items-center justify-center rounded-xl bg-primary-50 text-primary-600 dark:bg-primary-900/30 dark:text-primary-300">
            <Icon className="h-5 w-5" />
          </span>
          <div className="min-w-0">
            <h2 className="text-base font-bold text-slate-900 dark:text-white">{meta.title}</h2>
            <p className="text-xs text-slate-400 dark:text-slate-500">{meta.description}</p>
            <span className={`mt-1.5 inline-flex items-center rounded-full px-2 py-0.5 text-[11px] font-medium ${TONE_CLASS[badge.tone]}`}>
              {badge.label}
            </span>
          </div>
        </div>
        <div className="flex shrink-0 items-center gap-2">
          <span className="text-xs font-medium text-slate-500 dark:text-slate-400">
            {draft.enabled ? '启用' : '停用'}
          </span>
          <ToggleSwitch
            checked={draft.enabled}
            label={`${meta.title}启用开关`}
            onToggle={() => onDraftChange(modality, { enabled: !draft.enabled })}
          />
        </div>
      </header>

      <div className="mt-5 space-y-4">
        <Field label="模型厂商">
          <select
            value={draft.vendorCode}
            disabled={isReuseMode}
            onChange={(event) => onVendorChange(modality, event.target.value)}
            className={INPUT_CLASS}
          >
            <option value="">请选择厂商</option>
            {vendors.map(vendor => (
              <option key={vendor.code} value={vendor.code}>{vendor.name}</option>
            ))}
          </select>
          {currentVendor && (
            <p className="mt-1.5 font-mono text-[11px] text-slate-400 dark:text-slate-500">
              {currentVendor.baseUrl}
            </p>
          )}
        </Field>

        <Field label="推荐模型">
          <select
            value={isCustomModel ? CUSTOM_MODEL_VALUE : (draft.modelName || '')}
            disabled={models.length === 0}
            onChange={(event) => {
              if (event.target.value === CUSTOM_MODEL_VALUE) {
                onDraftChange(modality, { modelName: '' });
                return;
              }
              onDraftChange(modality, { modelName: event.target.value });
            }}
            className={INPUT_CLASS}
          >
            {models.length === 0 && <option value="">该厂商暂无预置模型</option>}
            {models.length > 0 && !draft.modelName && <option value="">请选择推荐模型</option>}
            {models.map(model => (
              <option key={model.id} value={model.id}>
                {model.label === model.id ? model.id : `${model.label} — ${model.id}`}
              </option>
            ))}
            {isCustomModel && <option value={CUSTOM_MODEL_VALUE}>自定义模型 ID</option>}
          </select>
        </Field>

        <Field label="模型 ID" hint="可填厂商最新模型名">
          <input
            type="text"
            maxLength={128}
            value={draft.modelName}
            placeholder="例如 qwen3.6-flash、glm-4v-flash"
            onChange={(event) => onDraftChange(modality, { modelName: event.target.value })}
            className={INPUT_CLASS}
          />
        </Field>

        {modality === 'VISION' && (
          <div className="rounded-xl border border-slate-200 px-4 py-3 dark:border-slate-600">
            <label className="flex items-start gap-3 text-sm text-slate-700 dark:text-slate-300">
              <input
                type="checkbox"
                checked={draft.reuseTextKey}
                disabled={!reuseAvailable}
                onChange={(event) => handleReuseToggle(event.target.checked)}
                className="mt-0.5 h-4 w-4 rounded border-slate-300 text-primary-600 focus:ring-primary-500 disabled:cursor-not-allowed"
              />
              <span>
                <span className="font-medium">复用文字模型的厂商与 API Key</span>
                <span className="mt-0.5 block text-xs text-slate-400 dark:text-slate-500">
                  {reuseAvailable
                    ? '两个模态使用同一家厂商的同一个 Key，只需维护一份额度'
                    : '请先保存文字模型配置后再勾选复用'}
                </span>
              </span>
            </label>
          </div>
        )}

        <Field label="API Key">
          <div className="relative">
            <input
              type={showKey ? 'text' : 'password'}
              value={draft.apiKey}
              disabled={isReuseMode}
              autoComplete="off"
              maxLength={512}
              placeholder={apiKeyPlaceholder}
              onChange={(event) => onDraftChange(modality, { apiKey: event.target.value })}
              className={`${INPUT_CLASS} pr-11`}
            />
            <button
              type="button"
              onClick={() => setShowKey(prev => !prev)}
              aria-label={showKey ? '隐藏 API Key' : '显示 API Key'}
              disabled={isReuseMode}
              className="absolute right-3 top-1/2 -translate-y-1/2 text-slate-400 transition-colors hover:text-slate-600 disabled:cursor-not-allowed disabled:opacity-40 dark:hover:text-slate-300"
            >
              {showKey ? <EyeOff className="h-4 w-4" /> : <Eye className="h-4 w-4" />}
            </button>
          </div>
          {isReuseMode && (
            <p className="mt-1.5 text-xs text-slate-400 dark:text-slate-500">
              将直接复用当前已保存的文字模型 Key
            </p>
          )}
        </Field>

        {testResult && (
          <div className={`flex items-start gap-2 rounded-xl px-3 py-2.5 text-xs ${
            testResult.success
              ? 'bg-emerald-50 text-emerald-700 dark:bg-emerald-900/30 dark:text-emerald-300'
              : 'bg-rose-50 text-rose-700 dark:bg-rose-900/30 dark:text-rose-300'
          }`}
          >
            {testResult.success
              ? <CheckCircle className="mt-0.5 h-4 w-4 shrink-0" />
              : <XCircle className="mt-0.5 h-4 w-4 shrink-0" />}
            <span className="min-w-0 break-all">{testResult.message}</span>
          </div>
        )}

        {error && (
          <p className="rounded-xl bg-rose-50 px-3 py-2 text-xs text-rose-600 dark:bg-rose-900/30 dark:text-rose-300">
            {error}
          </p>
        )}
      </div>

      <div className="mt-6 flex flex-wrap items-center gap-2 border-t border-slate-100 pt-4 dark:border-slate-700">
        <button
          type="button"
          onClick={handleTest}
          disabled={testing || saving}
          className={SECONDARY_BUTTON_CLASS}
        >
          {testing ? <Loader2 className="h-4 w-4 animate-spin" /> : <CheckCircle className="h-4 w-4" />}
          测试连接
        </button>
        <button
          type="button"
          onClick={handleSave}
          disabled={saving || testing}
          className={PRIMARY_BUTTON_CLASS}
        >
          {saving && <Loader2 className="h-4 w-4 animate-spin" />}
          保存
        </button>
        {slot.configured && (
          <button
            type="button"
            onClick={() => setConfirmClear(true)}
            disabled={saving || testing}
            className={DANGER_BUTTON_CLASS}
          >
            <Trash2 className="h-4 w-4" />
            清空
          </button>
        )}
      </div>

      <ConfirmDialog
        open={confirmClear}
        title={`清空${meta.title}配置`}
        message={`确定要清空${meta.title}的个人模型配置吗？清空后该模态会回到平台默认模型${
          allowPlatformFallback ? '（受月度体验额度限制）' : '（当前平台兜底已关闭，需要重新配置后才能使用）'
        }。`}
        confirmText="确定清空"
        cancelText="取消"
        confirmVariant="danger"
        loading={clearing}
        onConfirm={handleClear}
        onCancel={() => {
          if (!clearing) {
            setConfirmClear(false);
          }
        }}
      />
    </section>
  );
}

export default function MyModelsPage() {
  const [response, setResponse] = useState<UserByokModelsResponse | null>(null);
  const [drafts, setDrafts] = useState<Record<ByokModality, ByokSlotDraft> | null>(null);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [toast, setToast] = useState<{ message: string; type: 'success' | 'error' } | null>(null);

  const showToast = useCallback((message: string, type: 'success' | 'error' = 'success') => {
    setToast({ message, type });
    setTimeout(() => setToast(null), 3000);
  }, []);

  const loadData = useCallback(async () => {
    try {
      const data = await byokModelsApi.getMyModels();
      setResponse(data);
      setDrafts(draftsFromResponse(data));
      setLoadError(null);
    } catch (err) {
      setLoadError(err instanceof Error ? err.message : '加载我的模型配置失败');
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    loadData();
  }, [loadData]);

  const handleDraftChange = useCallback((modality: ByokModality, patch: Partial<ByokSlotDraft>) => {
    setDrafts(prev => (prev ? { ...prev, [modality]: { ...prev[modality], ...patch } } : prev));
  }, []);

  /** 换厂商时把模型名切到该厂商对应模态的首个推荐模型 */
  const handleVendorChange = useCallback((modality: ByokModality, vendorCode: string) => {
    setDrafts(prev => {
      if (!prev) {
        return prev;
      }
      const vendor = response?.vendors.find(item => item.code === vendorCode);
      const firstModel = recommendedModels(vendor, modality)[0]?.id ?? '';
      return {
        ...prev,
        [modality]: { ...prev[modality], vendorCode, modelName: firstModel, apiKey: '' },
      };
    });
  }, [response]);

  /** 保存/清空后重新拉取，草稿按最新已保存态重置，避免留着过期的 Key 输入 */
  const refreshAfterChange = useCallback(async (message: string) => {
    emitByokConfigChanged();
    showToast(message);
    await loadData();
  }, [loadData, showToast]);

  const handleSaved = useCallback((message: string) => {
    void refreshAfterChange(message);
  }, [refreshAfterChange]);

  const handleCleared = useCallback(() => {
    void refreshAfterChange('已清空个人模型配置');
  }, [refreshAfterChange]);

  if (loading) {
    return (
      <div className="flex min-h-[40vh] items-center justify-center">
        <Loader2 className="h-8 w-8 animate-spin text-primary-500" />
      </div>
    );
  }

  if (!response || !drafts) {
    return (
      <div className="mx-auto max-w-md rounded-2xl border border-slate-200 bg-white p-8 text-center dark:border-slate-700 dark:bg-slate-800">
        <KeyRound className="mx-auto h-8 w-8 text-slate-400" />
        <p className="mt-3 text-sm text-slate-500 dark:text-slate-400">{loadError ?? '加载失败'}</p>
        <button
          type="button"
          onClick={() => {
            setLoading(true);
            void loadData();
          }}
          className="mt-4 inline-flex items-center gap-1.5 rounded-xl bg-primary-500 px-4 py-2 text-sm font-medium text-white transition-colors hover:bg-primary-600"
        >
          <RefreshCw className="h-4 w-4" />
          重试
        </button>
      </div>
    );
  }

  const allowPlatformFallback = response.allowPlatformFallback;

  return (
    <div className="max-w-6xl">
      <div className="mb-6">
        <h1 className="text-xl font-bold text-slate-900 dark:text-white">我的模型</h1>
        <p className="mt-1 text-sm text-slate-500 dark:text-slate-400">
          配置个人文字与识图模型 API Key，测试通过后保存即可生效
        </p>
      </div>

      <div className="mb-6 rounded-2xl border border-slate-200 bg-white p-5 dark:border-slate-700 dark:bg-slate-800">
        <ul className="space-y-1.5 text-xs text-slate-500 dark:text-slate-400">
          {SAFETY_NOTES.map(note => (
            <li key={note} className="flex gap-2">
              <span className="mt-1.5 h-1 w-1 shrink-0 rounded-full bg-primary-400" />
              <span>{note}</span>
            </li>
          ))}
        </ul>
      </div>

      <div className="grid grid-cols-1 gap-6 xl:grid-cols-2">
        <SlotCard
          modality="TEXT"
          vendors={supportedVendors(response.vendors, 'TEXT')}
          slot={response.text}
          textSlot={response.text}
          allowPlatformFallback={allowPlatformFallback}
          draft={drafts.TEXT}
          onDraftChange={handleDraftChange}
          onVendorChange={handleVendorChange}
          onSaved={handleSaved}
          onCleared={handleCleared}
        />
        <SlotCard
          modality="VISION"
          vendors={supportedVendors(response.vendors, 'VISION')}
          slot={response.vision}
          textSlot={response.text}
          allowPlatformFallback={allowPlatformFallback}
          draft={drafts.VISION}
          onDraftChange={handleDraftChange}
          onVendorChange={handleVendorChange}
          onSaved={handleSaved}
          onCleared={handleCleared}
        />
      </div>

      <AnimatePresence>
        {toast && (
          <motion.div
            initial={{ opacity: 0, y: 50, x: '-50%' }}
            animate={{ opacity: 1, y: 0, x: '-50%' }}
            exit={{ opacity: 0, y: 50, x: '-50%' }}
            className={`fixed bottom-6 left-1/2 z-[60] flex items-center gap-2 rounded-xl px-5 py-3 text-sm font-medium text-white shadow-lg ${
              toast.type === 'success' ? 'bg-emerald-600' : 'bg-red-600'
            }`}
          >
            {toast.type === 'success'
              ? <CheckCircle className="h-4 w-4" />
              : <XCircle className="h-4 w-4" />}
            {toast.message}
          </motion.div>
        )}
      </AnimatePresence>
    </div>
  );
}

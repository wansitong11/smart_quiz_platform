import ConfirmDialog from './ConfirmDialog';
import { buildByokGuidePrompt, type ByokGuideEvent } from '../utils/byokGuide';

interface ByokGuideModalProps {
  event: ByokGuideEvent | null;
  onClose: () => void;
  onConfigure: () => void;
}

/**
 * 缺 Key / 超额引导弹窗：复用 ConfirmDialog，只负责把引导码翻译成一句人话
 * 并提供「去配置我的模型」入口。event 为 null 时不渲染。
 */
export default function ByokGuideModal({ event, onClose, onConfigure }: ByokGuideModalProps) {
  if (!event) {
    return null;
  }

  const prompt = buildByokGuidePrompt(event);

  return (
    <ConfirmDialog
      open
      title={prompt.title}
      message={(
        <div className="space-y-3">
          <p>{prompt.description}</p>
          {prompt.detail && (
            <p className="rounded-lg bg-slate-100 dark:bg-slate-700/50 px-3 py-2 text-xs text-slate-500 dark:text-slate-400">
              {prompt.detail}
            </p>
          )}
        </div>
      )}
      confirmText="去配置我的模型"
      cancelText="稍后再说"
      confirmVariant="primary"
      onConfirm={onConfigure}
      onCancel={onClose}
    />
  );
}

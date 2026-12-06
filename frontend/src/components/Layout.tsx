import {Link, Outlet, useLocation, useNavigate} from 'react-router-dom';
import {motion} from 'framer-motion';
// Calendar 随「学习计划」模块一起下线：恢复该模块时把 Calendar 加回 import
import {BookOpen, ChevronRight, ClipboardList, Database, FileStack, KeyRound, MessageSquare, Moon, Settings, ShieldCheck, Sparkles, Sun, Users,} from 'lucide-react';
import {useTheme} from '../hooks/useTheme';
import {useCallback, useEffect, useState} from 'react';
import UnifiedInterviewModal, {UnifiedInterviewConfig} from './UnifiedInterviewModal';
import ByokGuideModal from './ByokGuideModal';
import {ROUTES} from '../constants/routes';
import {useAuth} from '../context/AuthContext';
import QuotaRing from './QuotaRing';
import {aiUsageApi, type QuotaView} from '../api/aiCost';
import {getSidebarByokBadge, onByokConfigChanged, onByokGuide, type ByokGuideEvent} from '../utils/byokGuide';

interface NavItem {
  id: string;
  path: string;
  label: string;
  icon: React.ComponentType<{ className?: string }>;
  description?: string;
}

interface NavGroup {
  id: string;
  /** 分组标题；留空则不渲染这一行（例如「面试准备」已经不需要展示了） */
  title?: string;
  items: NavItem[];
}

export default function Layout() {
  const location = useLocation();
  const currentPath = location.pathname;
  const {theme, toggleTheme} = useTheme();
  const navigate = useNavigate();
  const {user} = useAuth();
  const [quota, setQuota] = useState<QuotaView | null>(null);
  const [byokGuideEvent, setByokGuideEvent] = useState<ByokGuideEvent | null>(null);
  const [interviewModalPreset, setInterviewModalPreset] = useState<{
    defaultMode: 'text' | 'voice';
    defaultResumeId?: number;
    title: string;
    subtitle: string;
    startButtonText: string;
  } | null>(null);

  useEffect(() => {
    if (!user) {
      setQuota(null);
      return;
    }
    let cancelled = false;
    aiUsageApi.quota()
      .then(value => {
        if (!cancelled) setQuota(value);
      })
      .catch(() => {
        if (!cancelled) setQuota(null);
      });
    const timer = window.setInterval(() => {
      aiUsageApi.quota()
        .then(value => {
          if (!cancelled) setQuota(value);
        })
        .catch(() => {
          // 轮询失败保留上一次结果，避免额度环短暂消失。
        });
    }, 60_000);
    return () => {
      cancelled = true;
      window.clearInterval(timer);
    };
  }, [currentPath, user]);

  const refreshQuota = useCallback(() => {
    aiUsageApi.quota().then(setQuota).catch(() => {});
  }, []);

  useEffect(() => {
    if (!user) {
      return;
    }
    // 「我的模型」页内已有自己的错误提示，不再叠加全局弹窗打扰
    const unsubscribeGuide = onByokGuide((event) => {
      if (currentPath !== ROUTES.settingsMyModels) {
        setByokGuideEvent(event);
      }
    });
    const unsubscribeConfig = onByokConfigChanged(refreshQuota);
    return () => {
      unsubscribeGuide();
      unsubscribeConfig();
    };
  }, [currentPath, refreshQuota, user]);

  const openInterviewModalWithResume = (resumeId: number) => {
    setInterviewModalPreset({
      defaultMode: 'text',
      defaultResumeId: resumeId,
      title: '开始模拟面试',
      subtitle: '配置面试参数，开始练习',
      startButtonText: '开始面试',
    });
  };

  const handleInterviewStart = (config: UnifiedInterviewConfig) => {
    setInterviewModalPreset(null);
    if (config.mode === 'text') {
      navigate(ROUTES.interviewCreate(crypto.randomUUID()), {
        state: {
          resumeId: config.resumeId,
          interviewConfig: {
            skillId: config.skillId,
            difficulty: config.difficulty,
            questionCount: config.questionCount,
            llmProvider: config.llmProvider,
          },
        },
      });
      return;
    }

    const params = new URLSearchParams({
      skillId: config.skillId,
      difficulty: config.difficulty,
    });
    navigate(`/voice-interview?${params.toString()}`, {
      state: {
        voiceConfig: {
          skillId: config.skillId,
          difficulty: config.difficulty,
          techEnabled: true,
          projectEnabled: true,
          hrEnabled: true,
          plannedDuration: config.plannedDuration,
          resumeId: config.resumeId,
          llmProvider: config.llmProvider,
        },
      },
    });
  };

  // 按业务模块组织的导航项
  const navGroups: NavGroup[] = [
    {
      id: 'interview',
      items: [
        { id: 'papers', path: '/papers', label: '试卷分析', icon: ClipboardList, description: '上传试卷，AI 切题并批改' },
        { id: 'resumes', path: '/history', label: '试卷管理', icon: FileStack, description: '管理上传的试卷与作答记录' },
        { id: 'quiz-hub', path: '/quiz-hub', label: '模拟测验', icon: Sparkles, description: '按学科知识板块组卷测验' },
        { id: 'wrong-questions', path: '/wrong-questions', label: '错题本', icon: BookOpen, description: '错题回顾与重练' },
        { id: 'interviews', path: '/interviews', label: '答题记录', icon: Users, description: '只看模拟测验与错题重练' },
        // 学习计划模块暂时下线：导航入口注释，页面与后端接口保留
        // { id: 'interview-schedule', path: '/interview-schedule', label: '学习计划', icon: Calendar, description: '管理学习安排' },
      ],
    },
    {
      id: 'knowledge',
      title: '知识库',
      items: [
        { id: 'kb-manage', path: '/knowledgebase', label: '知识库管理', icon: Database, description: '管理知识文档' },
        { id: 'kb-interview', path: '/knowledgebase-interview', label: '知识库考核', icon: BookOpen, description: '题库维护与考核' },
        { id: 'chat', path: '/knowledgebase/chat', label: '问答助手', icon: MessageSquare, description: '基于知识库问答' },
      ],
    },
    {
      id: 'system',
      title: '系统',
      items: [
        { id: 'settings', path: '/settings', label: '设置', icon: Settings, description: '账号、调用成本与系统配置' },
      ],
    },
  ];

  // 判断当前页面是否匹配导航项
  const isActive = (path: string) => {
    if (path.startsWith('#')) return false;
    if (path === '/history') {
      return currentPath === '/history'
        || currentPath === '/'
        || currentPath.startsWith('/history/')
        || currentPath === '/upload';
    }
    if (path === '/interview-hub') {
      return currentPath === '/interview-hub'
        || currentPath === ROUTES.interview
        || currentPath.startsWith('/interview/')
        || currentPath.startsWith('/voice-interview');
    }
    if (path === '/knowledgebase') {
      return currentPath === '/knowledgebase' || currentPath === '/knowledgebase/upload';
    }
    return currentPath.startsWith(path);
  };

  const byokBadge = getSidebarByokBadge(quota);

  return (
    <div className="flex min-h-screen bg-gradient-to-br from-slate-50 to-indigo-50 dark:from-slate-900 dark:to-slate-800">
      {/* 左侧边栏 */}
      <aside className="w-64 bg-white dark:bg-slate-900 border-r border-slate-100 dark:border-slate-700 fixed h-screen left-0 top-0 z-50 flex flex-col">
        {/* Logo */}
        <div className="p-6 border-b border-slate-100 dark:border-slate-700 flex items-center justify-between">
          <Link to="/history" className="flex items-center gap-3">
            <div className="w-10 h-10 bg-gradient-to-br from-primary-500 to-primary-600 rounded-xl flex items-center justify-center text-white shadow-lg shadow-primary-500/30">
              <Sparkles className="w-5 h-5" />
            </div>
            <div>
              <span className="text-lg font-bold text-slate-800 dark:text-white tracking-tight block">SMART QUIZ</span>
              <span className="text-xs text-slate-400 dark:text-slate-500">智能刷题助手</span>
            </div>
          </Link>
        </div>

        {/* 主题切换按钮 */}
        <div className="px-4 pb-2">
          <button
            onClick={toggleTheme}
            className="w-full flex items-center justify-center gap-2 px-3 py-2 rounded-lg bg-slate-100 dark:bg-slate-800 text-slate-600 dark:text-slate-300 hover:bg-slate-200 dark:hover:bg-slate-700 transition-colors"
          >
            {theme === 'dark' ? (
              <>
                <Sun className="w-4 h-4" />
                <span className="text-sm font-medium">浅色模式</span>
              </>
            ) : (
              <>
                <Moon className="w-4 h-4" />
                <span className="text-sm font-medium">深色模式</span>
              </>
            )}
          </button>
        </div>

        {/* 导航菜单 */}
        <nav className="flex-1 p-4 overflow-y-auto">
          <div className="space-y-6">
            {navGroups.map((group) => (
              <div key={group.id}>
                {/* 分组标题留空就不占位（「面试准备」已去掉） */}
                {group.title && (
                  <div className="px-3 mb-2">
                    <span className="text-xs font-semibold text-slate-400 dark:text-slate-500 uppercase tracking-wider">
                      {group.title}
                    </span>
                  </div>
                )}
                <div className="space-y-1">
                  {group.items.map((item) => {
                    const active = isActive(item.path);

                    return (
                      <Link
                        key={item.id}
                        to={item.path}
                        className={`group relative flex items-center gap-3 px-3 py-2.5 rounded-xl transition-all duration-200
                          ${active
                            ? 'bg-primary-50 dark:bg-primary-900/30 text-primary-600 dark:text-primary-400'
                            : 'text-slate-600 dark:text-slate-400 hover:bg-slate-50 dark:hover:bg-slate-800 hover:text-slate-900 dark:hover:text-white'
                          }`}
                      >
                        <div className={`w-9 h-9 rounded-lg flex items-center justify-center transition-colors
                          ${active
                            ? 'bg-primary-100 dark:bg-primary-900/50 text-primary-600 dark:text-primary-400'
                            : 'bg-slate-100 dark:bg-slate-800 text-slate-500 dark:text-slate-400 group-hover:bg-slate-200 dark:group-hover:bg-slate-700 group-hover:text-slate-700 dark:group-hover:text-white'
                          }`}
                        >
                          <item.icon className="w-5 h-5" />
                        </div>
                        <div className="flex-1 min-w-0">
                          <span className={`text-sm block ${active ? 'font-semibold' : 'font-medium'}`}>
                            {item.label}
                          </span>
                          {item.description && (
                            <span className="text-xs text-slate-400 dark:text-slate-500 truncate block">
                              {item.description}
                            </span>
                          )}
                        </div>
                        {active && <ChevronRight className="w-4 h-4 text-primary-400" />}
                      </Link>
                    );
                  })}
                </div>
              </div>
            ))}
          </div>
        </nav>

        {/* 底部信息 */}
        <div className="p-4 border-t border-slate-100 dark:border-slate-700">
          <Link
            to={ROUTES.settingsAccount}
            className="flex items-center gap-3 px-3 py-2.5 rounded-xl bg-gradient-to-r from-primary-50 to-indigo-50 dark:from-primary-900/30 dark:to-slate-800 hover:opacity-90 transition"
          >
            {quota && !quota.unlimited && <QuotaRing percent={quota.percent} />}
            <div className="min-w-0 flex-1">
              <p className="text-sm font-medium text-slate-800 dark:text-white truncate">
                {user?.displayName || user?.username || '未登录'}
              </p>
              <p className="text-xs text-slate-400 dark:text-slate-500 mt-0.5 truncate">
                {user?.roles?.map((role) => role.replace('ROLE_', '')).join('、') || '—'}
              </p>
              {(quota?.unlimited || byokBadge) && (
                <div className="mt-1 flex flex-wrap items-center gap-x-2 gap-y-0.5">
                  {quota?.unlimited && (
                    <span className="inline-flex items-center gap-1 text-[10px] font-medium text-emerald-600 dark:text-emerald-400">
                      <ShieldCheck className="h-3 w-3" /> 不限额度
                    </span>
                  )}
                  {byokBadge && (
                    <span className={`inline-flex items-center gap-1 text-[10px] font-medium ${
                      byokBadge.tone === 'emerald'
                        ? 'text-emerald-600 dark:text-emerald-400'
                        : 'text-amber-600 dark:text-amber-400'
                    }`}
                    >
                      <KeyRound className="h-3 w-3" /> {byokBadge.label}
                    </span>
                  )}
                </div>
              )}
            </div>
            <ChevronRight className="w-4 h-4 shrink-0 text-slate-400" />
          </Link>
        </div>
      </aside>

      {/* 主内容区 */}
      <main className="flex-1 ml-64 p-10 min-h-screen overflow-y-auto">
        <motion.div
          key={currentPath}
          initial={{ opacity: 0, y: 20 }}
          animate={{ opacity: 1, y: 0 }}
          exit={{ opacity: 0, y: -20 }}
          transition={{ duration: 0.3 }}
        >
          <Outlet context={{ openInterviewModalWithResume }} />
        </motion.div>
      </main>

      {/* 统一面试弹窗 */}
      <UnifiedInterviewModal
        isOpen={interviewModalPreset !== null}
        onClose={() => setInterviewModalPreset(null)}
        onStart={handleInterviewStart}
        defaultMode={interviewModalPreset?.defaultMode || 'text'}
        defaultResumeId={interviewModalPreset?.defaultResumeId}
        hideModeSwitch={interviewModalPreset?.defaultResumeId == null}
        title={interviewModalPreset?.title || '开始模拟面试'}
        subtitle={interviewModalPreset?.subtitle || '选择面试模式和主题，快速开始'}
        startButtonText={interviewModalPreset?.startButtonText || '开始面试'}
      />

      {/* 缺 Key / 超额引导弹窗：统一把用户送到「我的模型」 */}
      <ByokGuideModal
        event={byokGuideEvent}
        onClose={() => setByokGuideEvent(null)}
        onConfigure={() => {
          setByokGuideEvent(null);
          navigate(ROUTES.settingsMyModels);
        }}
      />

    </div>
  );
}

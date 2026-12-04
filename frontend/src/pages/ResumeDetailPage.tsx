import {useCallback, useEffect, useState} from 'react';
import {useLocation} from 'react-router-dom';
import {AnimatePresence, motion} from 'framer-motion';
import {historyApi, InterviewDetail, ResumeDetail} from '../api/history';
import AnalysisPanel from '../components/AnalysisPanel';
import InterviewPanel from '../components/InterviewPanel';
import InterviewDetailPanel from '../components/InterviewDetailPanel';
import PaperRecognitionPanel from '../components/paper-recognition/PaperRecognitionPanel';
import PaperOverviewPanel from '../components/paper-analysis/PaperOverviewPanel';
import { buildPaperAvailabilityView } from '../components/paper-analysis/paperAnalysisAvailability';
import {formatDateOnly} from '../utils/date';
import {BookOpen, CheckSquare, ChevronLeft, Clock, Download, MessageSquare, ScanText} from 'lucide-react';

interface ResumeDetailPageProps {
  resumeId: number;
  onBack: () => void;
  onStartPractice?: (sessionId: string) => void;
}

type TabType = 'analysis' | 'overview' | 'review' | 'interview';
type DetailViewType = 'list' | 'interviewDetail';

export default function ResumeDetailPage({
  resumeId,
  onBack,
  onStartPractice,
}: ResumeDetailPageProps) {
  const location = useLocation();
  const [resume, setResume] = useState<ResumeDetail | null>(null);
  const [loading, setLoading] = useState(true);
  const [activeTab, setActiveTab] = useState<TabType>('analysis');
  const [exporting, setExporting] = useState<string | null>(null);
  const [[page, direction], setPage] = useState([0, 0]);
  const [detailView, setDetailView] = useState<DetailViewType>('list');
  const [selectedInterview, setSelectedInterview] = useState<InterviewDetail | null>(null);
  const [loadingInterview, setLoadingInterview] = useState(false);
  const [reanalyzing, setReanalyzing] = useState(false);

  // 静默加载数据（用于轮询）
  const loadResumeDetailSilent = useCallback(async () => {
    try {
      const data = await historyApi.getResumeDetail(resumeId);
      setResume(data);
    } catch (err) {
      console.error('加载简历详情失败', err);
    }
  }, [resumeId]);

  const loadResumeDetail = useCallback(async () => {
    setLoading(true);
    try {
      const data = await historyApi.getResumeDetail(resumeId);
      setResume(data);
    } catch (err) {
      console.error('加载简历详情失败', err);
    } finally {
      setLoading(false);
    }
  }, [resumeId]);

  useEffect(() => {
    loadResumeDetail();
  }, [loadResumeDetail]);

  // 轮询：当分析状态为待处理时，每5秒刷新一次
  // 待处理判断：显式的 PENDING/PROCESSING 状态，或状态未定义且无分析结果
  useEffect(() => {
    const isProcessing = resume && (
      resume.recognitionStatus !== 'NEEDS_REVIEW'
      && resume.recognitionStatus !== 'FAILED'
      && (
        resume.analysisStatus === 'PENDING' ||
        resume.analysisStatus === 'PROCESSING' ||
        (resume.analysisStatus === undefined && (!resume.analyses || resume.analyses.length === 0))
      )
    );

    if (isProcessing && !loading) {
      const timer = setInterval(() => {
        loadResumeDetailSilent();
      }, 5000);

      return () => clearInterval(timer);
    }
  }, [resume, loading, loadResumeDetailSilent]);

  // 重新分析
  const handleReanalyze = async () => {
    if (resume?.recognitionStatus && resume.recognitionStatus !== 'NONE') {
      setActiveTab('review');
      setDetailView('list');
      setSelectedInterview(null);
      return;
    }
    try {
      setReanalyzing(true);
      await historyApi.reanalyze(resumeId);
      await loadResumeDetailSilent();
    } catch (err) {
      console.error('重新分析失败', err);
    } finally {
      setReanalyzing(false);
    }
  };

  // 检查是否需要自动打开面试详情
  useEffect(() => {
    const viewInterview = (location.state as { viewInterview?: string })?.viewInterview;
    if (viewInterview && resume) {
      // 切换到面试标签页
      setActiveTab('interview');
      // 加载并显示面试详情
      const loadAndViewInterview = async () => {
        setLoadingInterview(true);
        try {
          const detail = await historyApi.getInterviewDetail(viewInterview);
          setSelectedInterview(detail);
          setDetailView('interviewDetail');
        } catch (err) {
          console.error('加载答题详情失败', err);
        } finally {
          setLoadingInterview(false);
        }
      };
      loadAndViewInterview();
    }
  }, [location.state, resume]);

  const handleExportAnalysisPdf = async () => {
    setExporting('analysis');
    try {
      const blob = await historyApi.exportAnalysisPdf(resumeId);
      const url = window.URL.createObjectURL(blob);
      const a = document.createElement('a');
      a.href = url;
      a.download = `试卷解析报告_${resume?.filename || resumeId}.pdf`;
      document.body.appendChild(a);
      a.click();
      document.body.removeChild(a);
      window.URL.revokeObjectURL(url);
    } catch (err) {
      alert('导出失败，请重试');
    } finally {
      setExporting(null);
    }
  };

  const handleExportInterviewPdf = async (sessionId: string) => {
    setExporting(sessionId);
    try {
      const blob = await historyApi.exportInterviewPdf(sessionId);
      const url = window.URL.createObjectURL(blob);
      const a = document.createElement('a');
      a.href = url;
      a.download = `答题报告_${sessionId}.pdf`;
      document.body.appendChild(a);
      a.click();
      document.body.removeChild(a);
      window.URL.revokeObjectURL(url);
    } catch (err) {
      alert('导出失败，请重试');
    } finally {
      setExporting(null);
    }
  };

  /**
   * 试卷来源的场次直接复用试卷分析页（作答 / 报告），其余走面试详情。
   */
  const handleViewInterview = async (sessionId: string, sourceType?: string | null) => {
    if (sourceType === 'PAPER') {
      onStartPractice?.(sessionId);
      return;
    }
    setLoadingInterview(true);
    try {
      const detail = await historyApi.getInterviewDetail(sessionId);
      setSelectedInterview(detail);
      setDetailView('interviewDetail');
    } catch (err) {
      alert('加载答题详情失败');
    } finally {
      setLoadingInterview(false);
    }
  };

  /**
   * 开始作答：后端会复用未交卷的练习，已经交卷则基于同一份切题结果新开一次。
   */
  const handleStartPractice = async () => {
    if (!resume?.canStartPractice) return;
    try {
      const session = await historyApi.startPaperAttempt(resumeId);
      onStartPractice?.(session.sessionId);
    } catch (err) {
      console.error('开始作答失败', err);
      alert(err instanceof Error ? err.message : '开始作答失败，请稍后重试');
    }
  };

  const handleBackToInterviewList = () => {
    setDetailView('list');
    setSelectedInterview(null);
  };

  const handleDeleteInterview = async (sessionId: string) => {
    // 删除后重新加载简历详情
    await loadResumeDetail();
    // 如果删除的是当前查看的面试，返回列表
    if (selectedInterview?.sessionId === sessionId) {
      setDetailView('list');
      setSelectedInterview(null);
    }
  };

  const handleTabChange = (tab: TabType) => {
    const order: TabType[] = ['analysis', 'overview', 'review', 'interview'];
    const newPage = order.indexOf(tab);
    setPage([newPage, newPage > page ? 1 : -1]);
    setActiveTab(tab);
    setDetailView('list');
    setSelectedInterview(null);
  };

  const slideVariants = {
    enter: (direction: number) => ({
      x: direction > 0 ? 300 : -300,
      opacity: 0,
    }),
    center: {
      x: 0,
      opacity: 1,
    },
    exit: (direction: number) => ({
      x: direction < 0 ? 300 : -300,
      opacity: 0,
    }),
  };

  if (loading) {
    return (
      <div className="flex items-center justify-center h-96">
          <motion.div
              className="w-12 h-12 border-4 border-slate-200 dark:border-slate-600 border-t-primary-500 rounded-full"
          animate={{ rotate: 360 }}
          transition={{ duration: 1, repeat: Infinity, ease: "linear" }}
        />
      </div>
    );
  }

  if (!resume) {
    return (
      <div className="text-center py-20">
        <p className="text-red-500 mb-4">加载失败，请返回重试</p>
        <button onClick={onBack} className="px-6 py-2 bg-primary-500 text-white rounded-lg">返回列表</button>
      </div>
    );
  }

  const availabilityView = buildPaperAvailabilityView(resume);
  const isVisionPaper = !!resume.recognitionStatus && resume.recognitionStatus !== 'NONE';
  const overviewReady = resume.analysisStatus === 'COMPLETED'
    && resume.analysisAvailability !== 'MANUAL_REVIEW_REQUIRED'
    && (!resume.recognitionStatus
      || resume.recognitionStatus === 'NONE'
      || resume.recognitionStatus === 'READY');
  const tabs = [
    { id: 'analysis' as const, label: '试卷', icon: CheckSquare },
    { id: 'overview' as const, label: '试卷概览', icon: BookOpen },
    ...(isVisionPaper
      ? [{ id: 'review' as const, label: '识别审核', icon: ScanText }]
      : []),
    { id: 'interview' as const, label: '答题记录', icon: MessageSquare, count: resume.interviews?.length || 0 },
  ];

  return (
    <motion.div
      initial={{ opacity: 0 }}
      animate={{ opacity: 1 }}
      className="w-full"
    >
      {/* 顶部导航栏 */}
      <div className="flex justify-between items-center mb-8 flex-wrap gap-4">
        <div className="flex items-center gap-4">
            <motion.button
            onClick={detailView === 'interviewDetail' ? handleBackToInterviewList : onBack}
            className="w-10 h-10 bg-white dark:bg-slate-800 rounded-xl flex items-center justify-center text-slate-500 hover:bg-slate-50 dark:hover:bg-slate-700 hover:text-slate-700 dark:hover:text-slate-300 transition-all shadow-sm"
            whileHover={{ scale: 1.05 }}
            whileTap={{ scale: 0.95 }}
          >
            <ChevronLeft className="w-5 h-5" />
          </motion.button>
          <div>
              <h2 className="text-xl font-bold text-slate-900 dark:text-white">
              {detailView === 'interviewDetail' ? `答题详情 #${selectedInterview?.sessionId?.slice(-6) || ''}` : resume.filename}
            </h2>
              <p className="text-sm text-slate-500 dark:text-slate-400 flex items-center gap-1.5">
              <Clock className="w-4 h-4" />
                  {detailView === 'interviewDetail'
                ? `完成于 ${formatDateOnly(selectedInterview?.completedAt || selectedInterview?.createdAt || '')}`
                : `上传于 ${formatDateOnly(resume.uploadedAt)}`
              }
            </p>
          </div>
        </div>

        <div className="flex gap-3">
          {detailView === 'interviewDetail' && selectedInterview && (
            <motion.button
              onClick={() => handleExportInterviewPdf(selectedInterview.sessionId)}
              disabled={exporting === selectedInterview.sessionId}
              className="px-5 py-2.5 border border-slate-200 dark:border-slate-600 bg-white dark:bg-slate-800 rounded-xl text-slate-600 dark:text-slate-300 font-medium hover:bg-slate-50 transition-all disabled:opacity-50 flex items-center gap-2"
              whileHover={{ scale: 1.02 }}
              whileTap={{ scale: 0.98 }}
            >
              <Download className="w-4 h-4" />
              {exporting === selectedInterview.sessionId ? '导出中...' : '导出 PDF'}
            </motion.button>
          )}
          {/* 模拟面试入口已下线：模拟测验请走侧边栏「模拟测验」 */}
        </div>
      </div>

      {/* 标签页切换 - 仅在非面试详情时显示 */}
      {detailView !== 'interviewDetail' && (
          <div className="bg-white dark:bg-slate-800 rounded-2xl p-2 mb-6 inline-flex gap-1">
          {tabs.map((tab) => (
            <motion.button
              key={tab.id}
              onClick={() => handleTabChange(tab.id)}
              className={`relative px-6 py-3 rounded-xl font-medium flex items-center gap-2 transition-colors
                ${activeTab === tab.id ? 'text-primary-600 dark:text-primary-400' : 'text-slate-500 dark:text-slate-400 hover:text-slate-700 dark:hover:text-slate-200'}`}
              whileHover={{ scale: 1.02 }}
              whileTap={{ scale: 0.98 }}
            >
              {activeTab === tab.id && (
                <motion.div
                  layoutId="activeTab"
                  className="absolute inset-0 bg-primary-50 dark:bg-primary-900 rounded-xl"
                  transition={{ type: "spring", bounce: 0.2, duration: 0.6 }}
                />
              )}
              <span className="relative z-10 flex items-center gap-2">
                <tab.icon className="w-5 h-5" />
                {tab.label}
                {tab.count !== undefined && tab.count > 0 && (
                    <span
                        className="px-2 py-0.5 bg-primary-100 dark:bg-primary-900 text-primary-600 dark:text-primary-400 text-xs rounded-full">{tab.count}</span>
                )}
              </span>
            </motion.button>
          ))}
        </div>
      )}

      {/* 内容区域 */}
      <div className="relative overflow-hidden">
        {detailView === 'interviewDetail' && selectedInterview ? (
          <InterviewDetailPanel interview={selectedInterview} />
        ) : (
          <AnimatePresence initial={false} custom={direction} mode="wait">
            <motion.div
              key={activeTab}
              custom={direction}
              variants={slideVariants}
              initial="enter"
              animate="center"
              exit="exit"
              transition={{ type: "spring", stiffness: 300, damping: 30 }}
            >
              {activeTab === 'analysis' && (
                <AnalysisPanel
                  analysis={availabilityView.verifiedAnalysis}
                  analysisStatus={resume.analysisStatus}
                  analysisError={resume.analysisError}
                  recognitionStatus={resume.recognitionStatus}
                  reviewState={availabilityView.reviewState}
                  canStartPractice={availabilityView.canStartPractice}
                  canReanalyze={availabilityView.canReanalyze}
                  startActionLabel={availabilityView.startActionLabel}
                  manualReviewNotice={availabilityView.manualReviewNotice}
                  resumableDraftNotice={availabilityView.resumableDraftNotice}
                  legacyCompletedNotice={availabilityView.legacyCompletedNotice}
                  onReviewRecognition={() => handleTabChange('review')}
                  onExport={handleExportAnalysisPdf}
                  exporting={exporting === 'analysis'}
                  onReanalyze={handleReanalyze}
                  reanalyzing={reanalyzing}
                  onStartPractice={handleStartPractice}
                />
              )}
              {activeTab === 'overview' && (
                overviewReady ? (
                  <PaperOverviewPanel paperId={resumeId} />
                ) : (
                  <div className="bg-white dark:bg-slate-800 rounded-2xl p-12 text-center">
                    <BookOpen className="w-10 h-10 mx-auto mb-4 text-slate-400" />
                    <h3 className="text-lg font-semibold text-slate-700 dark:text-slate-200 mb-2">
                      {resume.analysisAvailability === 'MANUAL_REVIEW_REQUIRED'
                        ? '当前试卷暂不支持概览'
                        : '切题完成后可预览'}
                    </h3>
                    <p className="text-slate-500 dark:text-slate-400">
                      {resume.analysisAvailability === 'MANUAL_REVIEW_REQUIRED'
                        ? availabilityView.manualReviewNotice
                        : '当前试卷尚未完成识别或切题，请先完成后再查看试卷概览'}
                    </p>
                  </div>
                )
              )}
              {activeTab === 'review' && (
                <PaperRecognitionPanel
                  paperId={resumeId}
                  mode="management"
                  hasExistingExtraction={Boolean(resume.analyses?.length)}
                  onConfirmed={async () => {
                    await loadResumeDetailSilent();
                    setActiveTab('analysis');
                  }}
                />
              )}
              {activeTab === 'interview' && (
                <InterviewPanel
                  interviews={resume.interviews || []}
                  onViewInterview={handleViewInterview}
                  onExportInterview={handleExportInterviewPdf}
                  onDeleteInterview={handleDeleteInterview}
                  exporting={exporting}
                  loadingInterview={loadingInterview}
                />
              )}
            </motion.div>
          </AnimatePresence>
        )}
      </div>
    </motion.div>
  );
}

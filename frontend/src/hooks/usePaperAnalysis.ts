import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useSearchParams } from 'react-router-dom';
import { resumeApi } from '../api/resume';
import { historyApi, type InterviewDetail, type ResumeDetail } from '../api/history';
import { interviewApi } from '../api/interview';
import {
  isAnswerEmpty,
  toSubmitAnswer,
  type AnswerValue,
} from '../components/QuestionAnswerInput';
import type { InterviewQuestion, PaperDraftSnapshot, PaperTree } from '../types/interview';
import { summarizeCategories, summarizePaperScore } from '../utils/paperScore';
import { manualReviewMessage } from '../components/paper-analysis/paperAnalysisAvailability';

export type PaperAnalysisStage =
  | 'upload'
  | 'input'
  | 'recognition'
  | 'extracting'
  | 'ready'
  | 'practice'
  | 'grading'
  | 'report';

const ANSWERS_STORAGE_PREFIX = 'smart-quiz-paper-answers:';
const POLL_INTERVAL_MS = 2500;

interface ReportQuestionLike {
  questionIndex: number;
  category?: string | null;
  fullScore?: number | null;
}

/**
 * 试卷分析页状态机：负责 URL 现场恢复、轮询、作答暂存与各阶段动作。
 */
export function usePaperAnalysis() {
  const [searchParams, setSearchParams] = useSearchParams();
  const [stage, setStage] = useState<PaperAnalysisStage>('upload');
  const [paperDetail, setPaperDetail] = useState<ResumeDetail | null>(null);
  const [sessionId, setSessionId] = useState<string | null>(null);
  const [sessionPaperId, setSessionPaperId] = useState<number | null>(null);
  const [questions, setQuestions] = useState<InterviewQuestion[]>([]);
  const [paperTree, setPaperTree] = useState<PaperTree | null>(null);
  const [answers, setAnswers] = useState<Record<number, AnswerValue>>({});
  const [report, setReport] = useState<InterviewDetail | null>(null);
  const [submitting, setSubmitting] = useState(false);
  const [savingDraft, setSavingDraft] = useState(false);
  const [error, setError] = useState('');
  const [answersRevision, setAnswersRevision] = useState<number | null>(null);
  const [draftConflict, setDraftConflict] = useState<PaperDraftSnapshot | null>(null);
  const [invalidLocalDraft, setInvalidLocalDraft] = useState(false);
  const questionRefs = useRef<Record<number, HTMLDivElement | null>>({});

  const paperId = useMemo(() => {
    const value = searchParams.get('paper');
    return value ? Number(value) : null;
  }, [searchParams]);
  const sessionIdParam = searchParams.get('session');

  const loadQuestions = useCallback(async (id: string) => {
    const session = await interviewApi.getSession(id);
    const serverDraft = await interviewApi.getPaperDraft(id);
    setSessionId(id);
    setSessionPaperId(session.paperId ?? null);
    setQuestions(session.questions ?? []);
    setPaperTree(session.paperTree ?? null);
    const cached = localStorage.getItem(ANSWERS_STORAGE_PREFIX + id);
    const serverAnswers: Record<number, AnswerValue> = {};
    serverDraft.answers.forEach(answer => {
      serverAnswers[answer.questionIndex] = {
        selectedKeys: answer.selectedKeys ?? [], text: answer.answer ?? '',
      };
    });
    setAnswersRevision(serverDraft.revision);
    setDraftConflict(null);
    setInvalidLocalDraft(false);
    if (cached) {
      try {
        const raw: unknown = JSON.parse(cached);
        if (!raw || typeof raw !== 'object' || Array.isArray(raw)) throw new Error('Invalid draft');
        const record = raw as Record<string, unknown>;
        const versioned = 'baseRevision' in record || 'answers' in record;
        if (versioned && (!Number.isSafeInteger(record.baseRevision) || (record.baseRevision as number) < 0)) {
          throw new Error('Invalid revision');
        }
        const parsed = versioned ? record.answers : record;
        if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) throw new Error('Invalid answers');
        const migrated: Record<number, AnswerValue> = {};
        Object.entries(parsed as Record<string, AnswerValue | string>).forEach(([key, item]) => {
          if (!/^(0|[1-9]\d*)$/.test(key) || !Number.isSafeInteger(Number(key))) throw new Error('Invalid index');
          if (typeof item !== 'string' && (!item || typeof item !== 'object' || Array.isArray(item)
            || !Array.isArray(item.selectedKeys) || item.selectedKeys.some(value => typeof value !== 'string')
            || typeof item.text !== 'string')) throw new Error('Invalid answer');
          // 兼容早期版本把答案存成纯字符串的格式。
          migrated[Number(key)] = typeof item === 'string'
            ? { selectedKeys: [], text: item }
            : { selectedKeys: item.selectedKeys, text: item.text };
        });
        setAnswers(migrated);
        if (!versioned || record.baseRevision !== serverDraft.revision) {
          setDraftConflict(serverDraft);
        }
        return;
      } catch {
        setError('本地答案无法解析，请先备份后人工处理');
        setInvalidLocalDraft(true);
        setDraftConflict(serverDraft);
        return;
      }
    }
    setAnswers(serverAnswers);
  }, []);

  const loadReport = useCallback(async (id: string) => {
    const detail = await historyApi.getInterviewDetail(id);
    setReport(detail);
    if (detail.evaluateStatus === 'COMPLETED') {
      setStage('report');
    } else if (detail.evaluateStatus === 'FAILED') {
      setStage('report');
      setError(detail.evaluateError || '批改失败，请稍后重试');
    } else {
      setStage('grading');
    }
  }, []);

  const loadPaper = useCallback(async (id: number) => {
    const detail = await historyApi.getResumeDetail(id);
    setPaperDetail(detail);
    if (detail.canStartPractice) {
      setError('');
      setStage('ready');
      return;
    }
    if (detail.inputStatus && detail.inputStatus !== 'COMPLETED') {
      if (detail.inputStatus === 'FAILED') {
        setError(detail.inputError || '文件解析失败，请重试');
      } else {
        setError('');
      }
      setStage('input');
      return;
    }
    const recognition = detail.recognitionStatus;
    // 扫描件先进入识别 / 校对；确认切题后 recognitionStatus=EXTRACTING，回到切题进度。
    if (recognition && recognition !== 'NONE' && recognition !== 'READY'
      && recognition !== 'EXTRACTING') {
      setStage('recognition');
      return;
    }
    if (detail.analysisStatus === 'FAILED' || detail.analysisStatus === 'COMPLETED') {
      setError(detail.analysisError
        || (detail.analysisAvailability === 'MANUAL_REVIEW_REQUIRED'
          ? manualReviewMessage(detail)
          : '当前切题结果不可用，请先核对'));
      setStage('ready');
    } else {
      setStage('extracting');
    }
  }, []);

  useEffect(() => {
    let cancelled = false;
    const restore = async () => {
      try {
        if (sessionIdParam) {
          const detail = await historyApi.getInterviewDetail(sessionIdParam);
          if (cancelled) return;
          if (detail.status === 'COMPLETED' || detail.status === 'EVALUATED') {
            setSessionId(sessionIdParam);
            setReport(detail);
            if (detail.evaluateStatus && detail.evaluateStatus !== 'COMPLETED'
              && detail.evaluateStatus !== 'FAILED') {
              setStage('grading');
            } else {
              setStage('report');
            }
          } else {
            await loadQuestions(sessionIdParam);
            if (!cancelled) setStage('practice');
          }
        } else if (paperId) {
          await loadPaper(paperId);
        }
      } catch (err) {
        if (!cancelled) {
          setError(err instanceof Error ? err.message : '加载失败');
        }
      }
    };
    restore();
    return () => {
      cancelled = true;
    };
  }, [paperId, sessionIdParam, loadPaper, loadQuestions]);

  useEffect(() => {
    if (stage !== 'input' || !paperId || paperDetail?.inputStatus === 'FAILED') return;
    const timer = window.setInterval(() => {
      loadPaper(paperId).catch(() => undefined);
    }, POLL_INTERVAL_MS);
    return () => window.clearInterval(timer);
  }, [stage, paperId, paperDetail?.inputStatus, loadPaper]);

  useEffect(() => {
    if (stage !== 'extracting' || !paperId) return;
    const timer = window.setInterval(() => {
      loadPaper(paperId).catch(() => undefined);
    }, POLL_INTERVAL_MS);
    return () => window.clearInterval(timer);
  }, [stage, paperId, loadPaper]);

  useEffect(() => {
    if (stage !== 'grading' || !sessionId) return;
    const timer = window.setInterval(() => {
      loadReport(sessionId).catch(() => undefined);
    }, POLL_INTERVAL_MS);
    return () => window.clearInterval(timer);
  }, [stage, sessionId, loadReport]);

  useEffect(() => {
    if (!sessionId || stage !== 'practice' || answersRevision === null || draftConflict) return;
    localStorage.setItem(ANSWERS_STORAGE_PREFIX + sessionId,
      JSON.stringify({ baseRevision: answersRevision, answers }));
  }, [answers, sessionId, stage, answersRevision, draftConflict]);

  const keepServerDraft = () => {
    if (!draftConflict || !sessionId) return;
    const restored: Record<number, AnswerValue> = {};
    draftConflict.answers.forEach(answer => {
      restored[answer.questionIndex] = { selectedKeys: answer.selectedKeys ?? [], text: answer.answer ?? '' };
    });
    setAnswers(restored);
    setAnswersRevision(draftConflict.revision);
    localStorage.setItem(ANSWERS_STORAGE_PREFIX + sessionId,
      JSON.stringify({ baseRevision: draftConflict.revision, answers: restored }));
    setDraftConflict(null);
    setError('');
  };

  const keepLocalDraft = () => {
    if (!draftConflict || !sessionId || invalidLocalDraft) return;
    setAnswersRevision(draftConflict.revision);
    localStorage.setItem(ANSWERS_STORAGE_PREFIX + sessionId,
      JSON.stringify({ baseRevision: draftConflict.revision, answers }));
    setDraftConflict(null);
    setError('');
  };

  const handleSaveDraft = async () => {
    if (!sessionId || answersRevision === null || draftConflict || savingDraft || submitting) return;
    setSavingDraft(true);
    setError('');
    try {
      const items = questions.map(question => ({
        questionIndex: question.questionIndex,
        questionType: question.questionType ?? null,
        selectedKeys: answers[question.questionIndex]?.selectedKeys ?? [],
        answer: answers[question.questionIndex]?.text ?? '',
      }));
      const result = await interviewApi.savePaperDraft(sessionId, answersRevision, items);
      if (result.code === 3011) {
        setDraftConflict(result.data as PaperDraftSnapshot);
        return;
      }
      if (result.code !== 200 || !result.data || !('savedCount' in result.data)) {
        throw new Error(result.message || '保存失败，请重试');
      }
      setAnswersRevision(result.data.revision);
      localStorage.setItem(ANSWERS_STORAGE_PREFIX + sessionId,
        JSON.stringify({ baseRevision: result.data.revision, answers }));
    } catch (err) {
      setError(err instanceof Error ? err.message : '保存失败，请重试');
    } finally {
      setSavingDraft(false);
    }
  };

  const handleReanalyze = async () => {
    if (!paperId) return;
    setError('');
    setStage('extracting');
    try {
      await resumeApi.reanalyze(paperId);
      await loadPaper(paperId);
    } catch (err) {
      setError(err instanceof Error ? err.message : '重新切题失败');
    }
  };

  const handleRetryInput = async () => {
    if (!paperId) return;
    setError('');
    setPaperDetail(previous => previous
      ? { ...previous, inputStatus: 'PENDING', inputError: null }
      : previous);
    setStage('input');
    try {
      await resumeApi.reanalyze(paperId);
      await loadPaper(paperId);
    } catch (err) {
      setError(err instanceof Error ? err.message : '重新解析失败');
      void loadPaper(paperId).catch(() => undefined);
    }
  };

  /**
   * 从试卷进入时按试卷 ID 开；从报告进入时按会话对应的试卷开。
   */
  const handleStartPractice = async () => {
    if (paperId && !paperDetail?.canStartPractice) {
      setError('当前切题结果不可用，请先核对');
      return;
    }
    if (!paperId && !sessionId) {
      setError('该材料还没有生成练习，请先等待切题完成');
      return;
    }
    setError('');
    try {
      const session = paperId
        ? await historyApi.startPaperAttempt(paperId)
        : await interviewApi.startNewAttempt(sessionId as string);
      await loadQuestions(session.sessionId);
      setSearchParams({ session: session.sessionId });
      setStage('practice');
    } catch (err) {
      setError(err instanceof Error ? err.message : '打不开练习');
    }
  };

  const handleSubmit = async () => {
    if (!sessionId || answersRevision === null || draftConflict || savingDraft) return;
    const blank = questions.filter(question => isAnswerEmpty(answers[question.questionIndex])).length;
    const confirmed = window.confirm(
      blank > 0
        ? `还有 ${blank} 道题没有作答，交卷后这些题按 0 分计。确定交卷吗？`
        : '确定交卷吗？交卷后将立即开始批改。'
    );
    if (!confirmed) return;

    setSubmitting(true);
    setError('');
    try {
      const items = questions.map(question => {
          const submit = toSubmitAnswer(answers[question.questionIndex]);
          return {
            questionIndex: question.questionIndex,
            questionType: question.questionType ?? null,
            selectedKeys: submit.selectedKeys,
            answer: submit.answer,
          };
        });
      const draftItems = items.map(item => ({
        ...item,
        answer: answers[item.questionIndex]?.text ?? '',
      }));
      const saved = await interviewApi.savePaperDraft(sessionId, answersRevision, draftItems);
      if (saved.code === 3011) {
        setDraftConflict(saved.data as PaperDraftSnapshot);
        return;
      }
      if (saved.code !== 200 || !saved.data || !('savedCount' in saved.data)) {
        throw new Error(saved.message || '保存失败，请重试');
      }
      const savedRevision = saved.data.revision;
      setAnswersRevision(savedRevision);
      localStorage.setItem(ANSWERS_STORAGE_PREFIX + sessionId,
        JSON.stringify({ baseRevision: savedRevision, answers }));
      const submitted = await interviewApi.submitWholePaper(sessionId, items, savedRevision);
      if (submitted.code === 3011) {
        setDraftConflict(submitted.data as PaperDraftSnapshot);
        return;
      }
      if (submitted.code !== 200) throw new Error(submitted.message || '交卷失败');
      localStorage.removeItem(ANSWERS_STORAGE_PREFIX + sessionId);
      setStage('grading');
      await loadReport(sessionId);
    } catch (err) {
      setError(err instanceof Error ? err.message : '交卷失败');
    } finally {
      setSubmitting(false);
    }
  };

  const scrollToQuestion = (questionIndex: number) => {
    questionRefs.current[questionIndex]?.scrollIntoView({ behavior: 'smooth', block: 'center' });
  };

  const handleRecognitionConfirmed = () => {
    if (!paperId) return;
    setStage('extracting');
    void loadPaper(paperId);
  };

  const reportQuestions = useMemo<ReportQuestionLike[]>(() => {
    if (!report) return [];
    const raw = (report.questions ?? []) as ReportQuestionLike[];
    if (raw.length > 0) return raw;
    return (report.answers ?? []).map(answer => ({
      questionIndex: answer.questionIndex,
      category: answer.category,
      fullScore: null,
    }));
  }, [report]);

  const scoreSummary = useMemo(
    () => summarizePaperScore(reportQuestions, report?.answers ?? []),
    [reportQuestions, report]
  );
  const categoryStats = useMemo(
    () => summarizeCategories(reportQuestions, report?.answers ?? []),
    [reportQuestions, report]
  );
  const weakCategories = categoryStats.filter(stat => stat.questionCount > 0).slice(0, 3);
  const answeredCount = questions.filter(
    question => !isAnswerEmpty(answers[question.questionIndex])
  ).length;
  const totalFullScore = questions.reduce((sum, question) => sum + (question.fullScore ?? 0), 0);

  return {
    stage,
    paperId,
    paperDetail,
    sessionId,
    sessionPaperId,
    questions,
    paperTree,
    answers,
    report,
    submitting,
    savingDraft,
    draftConflict,
    invalidLocalDraft,
    error,
    questionRefs,
    scoreSummary,
    weakCategories,
    answeredCount,
    totalFullScore,
    setAnswers,
    openPaper: (id: number) => setSearchParams({ paper: String(id) }),
    handleReanalyze,
    handleRetryInput,
    handleStartPractice,
    handleSubmit,
    handleSaveDraft,
    keepServerDraft,
    keepLocalDraft,
    handleRecognitionConfirmed,
    scrollToQuestion,
  };
}

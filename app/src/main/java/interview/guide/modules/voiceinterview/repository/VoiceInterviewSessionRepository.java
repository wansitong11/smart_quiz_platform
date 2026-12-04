package interview.guide.modules.voiceinterview.repository;

import interview.guide.modules.voiceinterview.model.OralPracticeSessionEntity;
import interview.guide.modules.voiceinterview.model.OralPracticeSessionEntity.InterviewPhase;
import interview.guide.modules.voiceinterview.model.VoiceInterviewSessionStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import jakarta.persistence.LockModeType;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * 语音面试会话Repository
 */
@Repository
public interface VoiceInterviewSessionRepository extends JpaRepository<OralPracticeSessionEntity, Long> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT s FROM OralPracticeSessionEntity s WHERE s.id = :sessionId")
    Optional<OralPracticeSessionEntity> findByIdForUpdate(@Param("sessionId") Long sessionId);

    /**
     * 根据用户ID查找所有会话，按开始时间倒序
     */
    List<OralPracticeSessionEntity> findByUserIdOrderByStartTimeDesc(String userId);

    /**
     * 查找指定状态且结束时间早于给定时间的会话
     * Note: Queries the AsyncTaskStatus field, not InterviewPhase
     */
    Optional<OralPracticeSessionEntity> findByStatusAndEndTimeBefore(
        interview.guide.common.model.AsyncTaskStatus status,
        LocalDateTime time
    );

    /**
     * Find all sessions for a user, ordered by update time
     */
    List<OralPracticeSessionEntity> findByUserIdOrderByUpdatedAtDesc(String userId);

    /**
     * Find sessions by user and status, ordered by update time
     */
    List<OralPracticeSessionEntity> findByUserIdAndStatusOrderByUpdatedAtDesc(
        String userId,
        VoiceInterviewSessionStatus status
    );

    List<OralPracticeSessionEntity> findByStatusAndStartTimeBefore(
        VoiceInterviewSessionStatus status,
        LocalDateTime time
    );

    List<OralPracticeSessionEntity> findByEvaluateStatusAndUpdatedAtBefore(
        interview.guide.common.model.AsyncTaskStatus evaluateStatus,
        LocalDateTime time
    );

    @Transactional
    @Modifying
    @Query("UPDATE OralPracticeSessionEntity s SET s.evaluateStatus = 'PROCESSING', "
        + "s.evaluateError = null, s.updatedAt = :now WHERE s.id = :sessionId "
        + "AND s.evaluateStatus = 'PENDING'")
    int tryMarkEvaluateProcessing(@Param("sessionId") Long sessionId,
                                  @Param("now") LocalDateTime now);

    @Transactional
    @Modifying
    @Query("UPDATE OralPracticeSessionEntity s SET s.evaluateStatus = 'PROCESSING', "
        + "s.evaluateAttemptId = :attemptId, s.evaluateError = null, s.updatedAt = :now "
        + "WHERE s.id = :sessionId AND s.evaluateStatus = 'PENDING'")
    int claimEvaluation(@Param("sessionId") Long sessionId, @Param("attemptId") String attemptId,
                        @Param("now") LocalDateTime now);

    @Transactional
    @Modifying
    @Query("UPDATE OralPracticeSessionEntity s SET s.evaluateStatus = 'FAILED', "
        + "s.evaluateError = :error, s.updatedAt = :now WHERE s.id = :sessionId "
        + "AND s.evaluateStatus = 'PROCESSING' AND s.evaluateAttemptId = :attemptId")
    int failEvaluationAttempt(@Param("sessionId") Long sessionId, @Param("attemptId") String attemptId,
                              @Param("error") String error, @Param("now") LocalDateTime now);

    @Transactional
    @Modifying
    @Query("UPDATE OralPracticeSessionEntity s SET s.evaluateStatus = 'PENDING', "
        + "s.evaluateAttemptId = null, s.evaluateError = null, s.updatedAt = :now "
        + "WHERE s.id = :sessionId AND s.evaluateStatus = 'PROCESSING' "
        + "AND s.evaluateAttemptId = :attemptId")
    int resetEvaluationAttempt(@Param("sessionId") Long sessionId, @Param("attemptId") String attemptId,
                               @Param("now") LocalDateTime now);

    @Transactional
    @Modifying
    @Query("UPDATE OralPracticeSessionEntity s SET s.evaluateStatus = 'FAILED', "
        + "s.evaluateError = '评估超时，请重新触发', s.updatedAt = :now "
        + "WHERE s.id = :sessionId AND s.evaluateStatus = 'PROCESSING' "
        + "AND s.updatedAt < :threshold AND s.evaluateAttemptId = :attemptId")
    int failStaleEvaluationAttempt(@Param("sessionId") Long sessionId,
        @Param("attemptId") String attemptId, @Param("threshold") LocalDateTime threshold,
        @Param("now") LocalDateTime now);

    @Transactional
    @Modifying
    @Query("UPDATE OralPracticeSessionEntity s SET s.evaluateError = null, s.updatedAt = :now "
        + "WHERE s.id = :sessionId AND s.evaluateStatus = 'PENDING' AND s.updatedAt < :threshold")
    int touchStalePendingEvaluation(@Param("sessionId") Long sessionId,
        @Param("threshold") LocalDateTime threshold, @Param("now") LocalDateTime now);

    @Transactional
    @Modifying
    @Query("UPDATE OralPracticeSessionEntity s SET s.evaluateStatus = 'PENDING', "
        + "s.evaluateError = null, s.evaluateAttemptId = null, s.updatedAt = :now "
        + "WHERE s.id = :sessionId AND (s.evaluateStatus IS NULL OR s.evaluateStatus IN ('PENDING','FAILED') "
        + "OR (s.evaluateStatus = 'COMPLETED' AND s.evaluateCompletedAttemptId IS NULL))")
    int requestEvaluation(@Param("sessionId") Long sessionId, @Param("now") LocalDateTime now);

    @Transactional
    @Modifying
    @Query("UPDATE OralPracticeSessionEntity s SET s.evaluateStatus = 'COMPLETED', "
        + "s.evaluateError = null, s.updatedAt = :now WHERE s.id = :sessionId "
        + "AND s.evaluateStatus = 'PROCESSING'")
    int completeEvaluateIfProcessing(@Param("sessionId") Long sessionId,
                                     @Param("now") LocalDateTime now);

    @Transactional
    @Modifying
    @Query("UPDATE OralPracticeSessionEntity s SET s.evaluateStatus = 'FAILED', "
        + "s.evaluateError = :error, s.updatedAt = :now WHERE s.id = :sessionId "
        + "AND s.evaluateStatus = 'PROCESSING'")
    int failEvaluateIfProcessing(@Param("sessionId") Long sessionId,
                                 @Param("error") String error,
                                 @Param("now") LocalDateTime now);

    @Transactional
    @Modifying
    @Query("UPDATE OralPracticeSessionEntity s SET s.evaluateStatus = 'PENDING', "
        + "s.evaluateError = null, s.updatedAt = :now WHERE s.id = :sessionId "
        + "AND s.evaluateStatus = 'PROCESSING'")
    int resetEvaluateToPending(@Param("sessionId") Long sessionId,
                               @Param("now") LocalDateTime now);

    @Transactional
    @Modifying
    @Query("UPDATE OralPracticeSessionEntity s SET s.evaluateStatus = 'FAILED', "
        + "s.evaluateError = :error, s.updatedAt = :now WHERE s.id = :sessionId "
        + "AND s.evaluateStatus = 'PENDING'")
    int failEvaluateIfPending(@Param("sessionId") Long sessionId,
                              @Param("error") String error,
                              @Param("now") LocalDateTime now);
}

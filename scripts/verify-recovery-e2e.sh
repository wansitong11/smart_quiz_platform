#!/usr/bin/env bash
# 异步恢复端到端验收：真实终止 worker、重启消费者与恢复调度器。
#
# 覆盖的三件事：
#   1) 原文件已上传到对象存储、但进程没来得及标记状态就被杀掉
#      → 恢复调度器接管、校验对象、补投输入任务，整条链路只发布一份页面；
#   2) 切题任务真实在途（消费者已领取、模型调用挂起）时 kill -9 应用进程
#      → 重启后恢复调度器回收旧执行权并重跑，不产生重复会话、不残留孤儿会话；
#   3) 再次重启不产生任何重复副作用（页面数、会话数、候选对象数都不变）。
#
# 明确不覆盖：切题的模型输出正确性。CI 内没有真实模型，模型地址指向本地黑洞端口，
# 因此被杀的切题任务最终会以"模型不可用"收敛到 FAILED——E2E 校验的是
# "被杀 → 恢复 → 不重复"，不是"模型答得对"。
#
# 用法（CI 内）：scripts/verify-recovery-e2e.sh
set -Eeuo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

DB_NAME="${E2E_DB_NAME:-smart_quiz_e2e}"
DB_USER="${E2E_DB_USER:-e2e}"
DB_PASSWORD="${E2E_DB_PASSWORD:-e2e}"
PG_PORT="${E2E_PG_PORT:-5433}"
REDIS_PORT="${E2E_REDIS_PORT:-6380}"
REDIS_DB="${E2E_REDIS_DB:-3}"
S3_PORT="${E2E_S3_PORT:-9001}"
S3_BUCKET="${E2E_S3_BUCKET:-smart-quiz-e2e}"
APP_PORT="${E2E_APP_PORT:-18080}"
LLM_PORT="${E2E_LLM_PORT:-18999}"
OWNER_ID=4242
WORK_DIR="${E2E_WORK_DIR:-$ROOT/build/recovery-e2e}"

# 恢复调度器的阈值用基础配置里的占位符注入（APP_ASYNC_RECOVERY_*）。
# 注意属性名带连字符时，relaxed binding 要求把连字符换成下划线，
# 但这里走的是 application.yml 里写好的占位符，用占位符里的原名最稳。
COMMON_ENV=(
  APP_ASYNC_RECOVERY_PAPER_INPUT_INTERVAL_MS=2000
  APP_ASYNC_RECOVERY_PAPER_INPUT_PENDING_THRESHOLD=8s
  APP_ASYNC_RECOVERY_PAPER_INPUT_PROCESSING_THRESHOLD=8s
  APP_ASYNC_RECOVERY_PAPER_INPUT_BATCH_SIZE=20
  APP_ASYNC_RECOVERY_PAPER_INPUT_MAX_RECOVERY_COUNT=5
  APP_ASYNC_RECOVERY_RESUME_INTERVAL_MS=2000
  APP_ASYNC_RECOVERY_RESUME_BATCH_SIZE=20
  APP_ASYNC_RECOVERY_RESUME_MAX_RECOVERY_COUNT=5
  APP_ASYNC_RECOVERY_VECTORIZE_INTERVAL_MS=2000
  APP_ASYNC_RECOVERY_VECTORIZE_BATCH_SIZE=20
  APP_ASYNC_RECOVERY_VECTORIZE_MAX_RECOVERY_COUNT=5
)

# 第一次启动：切题/向量化的处理阈值放长，保证"在途任务"在被 kill 之前
# 不会被这个进程自己的恢复调度器抢走；唯一例外是刚种下的知识库，
# 它走 pending 路径必须被接管。
APP_FIRST_ENV=(
  "${COMMON_ENV[@]}"
  APP_ASYNC_RECOVERY_RESUME_PENDING_THRESHOLD=10m
  APP_ASYNC_RECOVERY_RESUME_PROCESSING_THRESHOLD=10m
  APP_ASYNC_RECOVERY_VECTORIZE_PENDING_THRESHOLD=8s
  APP_ASYNC_RECOVERY_VECTORIZE_PROCESSING_THRESHOLD=10m
)

# 第二次、第三次启动：处理阈值放短，被杀掉的在途任务必须在重启后被立刻回收。
APP_RESTART_ENV=(
  "${COMMON_ENV[@]}"
  APP_ASYNC_RECOVERY_RESUME_PENDING_THRESHOLD=10m
  APP_ASYNC_RECOVERY_RESUME_PROCESSING_THRESHOLD=8s
  APP_ASYNC_RECOVERY_VECTORIZE_PENDING_THRESHOLD=10m
  APP_ASYNC_RECOVERY_VECTORIZE_PROCESSING_THRESHOLD=8s
)

APP_PID=""
BLACKHOLE_PID=""
P1_ID=""
P2_ID=""
KB_ID=""

log() { printf '[e2e] %s\n' "$*"; }

fail() {
  printf '[e2e][FAIL] %s\n' "$*" >&2
  dump_state
  exit 1
}

pg_container() {
  docker ps --filter "ancestor=pgvector/pgvector:pg16" -q | head -n 1
}

redis_container() {
  docker ps --filter "ancestor=redis:7-alpine" -q | head -n 1
}

psql_q() {
  # -q 必须带：否则 psql 会把 "INSERT 0 1" 这类命令标签混进捕获的返回值里，
  # 后面拼 SQL 时会把整条语句弄脏。
  docker exec -e PGPASSWORD="$DB_PASSWORD" "$(pg_container)" \
    psql -v ON_ERROR_STOP=1 -q -U "$DB_USER" -d "$DB_NAME" -tAc "$1"
}

redis_q() {
  docker exec "$(redis_container)" redis-cli -n "$REDIS_DB" "$@"
}

# 轮询直到命令输出等于期望值，超时直接失败（失败时打印最后一次实际值）。
wait_cmd() {
  local cmd="$1" expected="$2" timeout="$3" what="$4"
  local deadline=$((SECONDS + timeout)) last=""
  while (( SECONDS < deadline )); do
    last="$(eval "$cmd" 2>/dev/null | tr -d '[:space:]' || true)"
    if [[ "$last" == "$expected" ]]; then
      log "已就绪: $what = $expected"
      return 0
    fi
    sleep 2
  done
  fail "等待超时: $what，期望 $expected，实际 ${last:-<空>}"
}

wait_sql() {
  wait_cmd "psql_q $(printf '%q' "$1")" "$2" "$3" "$4"
}

# 等到执行代次换新：说明消费者已经接管，旧任务遗留物会留在库里等新任务清理。
wait_attempt_changed() {
  local table="$1" id="$2" old="$3" column="$4" timeout="$5" what="$6"
  local deadline=$((SECONDS + timeout)) last=""
  while (( SECONDS < deadline )); do
    last="$(psql_q "SELECT coalesce($column,'') FROM $table WHERE id = $id")"
    if [[ -n "$last" && "$last" != "$old" ]]; then
      log "已就绪: $what = $last"
      return 0
    fi
    sleep 2
  done
  fail "等待超时: $what，期望 != $old，实际 ${last:-<空>}"
}

orphan_vector_count() {
  psql_q "SELECT count(*) FROM vector_store WHERE metadata->>'kb_target_id' = '$KB_ID' AND metadata->>'kb_vector_job_id' = 'e2e-old-job'"
}

official_vector_count() {
  psql_q "SELECT count(*) FROM vector_store WHERE metadata->>'kb_id' = '$KB_ID'"
}

other_vector_count() {
  psql_q "SELECT count(*) FROM vector_store WHERE metadata->>'kb_id' = '999999'"
}

dump_state() {
  log "---- 当前隔离库状态 ----"
  psql_q "SELECT id, analysis_status, coalesce(analysis_attempt_id,''), input_status,
                 input_upload_status, coalesce(input_task_id,''), analysis_recovery_count
          FROM practice_papers ORDER BY id" 2>/dev/null || true
  psql_q "SELECT id, vector_status, coalesce(vector_attempt_id,''), vector_recovery_count
           FROM knowledge_bases ORDER BY id" 2>/dev/null || true
  psql_q "SELECT coalesce(metadata->>'kb_id','') AS kb_id,
                  coalesce(metadata->>'kb_vector_job_id','') AS job_id, count(*)
           FROM vector_store GROUP BY 1, 2 ORDER BY 1" 2>/dev/null || true
  log "---- 应用进程 ----"
  ps -ef | grep -E "java -jar|llm_blackhole" | grep -v grep || true
}

assert_eq() {
  local actual="$1" expected="$2" what="$3"
  if [[ "$actual" != "$expected" ]]; then
    fail "$what 期望 $expected，实际 $actual"
  fi
  log "断言通过: $what = $actual"
}

assert_ge() {
  local actual="$1" min="$2" what="$3"
  if (( actual < min )); then
    fail "$what 期望 >= $min，实际 $actual"
  fi
  log "断言通过: $what = $actual (>= $min)"
}

# ---------------------------------------------------------------- 隔离前置检查

assert_isolated() {
  local pg redis
  pg="$(pg_container)"
  [[ -n "$pg" ]] || fail "找不到本次作业的 PostgreSQL 容器"
  redis="$(redis_container)"
  [[ -n "$redis" ]] || fail "找不到本次作业的 Redis 容器"

  assert_eq "$(psql_q 'SELECT current_database()')" "$DB_NAME" "当前数据库"
  assert_eq "$(psql_q 'SELECT count(*) FROM pg_database WHERE datname = $$smart_quiz$$')" "0" \
    "隔离容器内共享库 smart_quiz 的数量"

  redis_q SET "e2e:probe" "ok" >/dev/null
  assert_eq "$(docker exec "$redis" redis-cli -n 0 EXISTS e2e:probe)" "0" \
    "Redis 0 号库未被本次作业写入"
  redis_q DEL "e2e:probe" >/dev/null

  curl -fsS "http://localhost:${S3_PORT}/${S3_BUCKET}" >/dev/null \
    || fail "隔离桶 ${S3_BUCKET} 不可访问"
  log "隔离前置检查通过: db=${DB_NAME} redis_db=${REDIS_DB} bucket=${S3_BUCKET}"
}

# ---------------------------------------------------------------- 应用生命周期

start_app() {
  local label="$1"
  shift
  local logfile="$WORK_DIR/app-${label}.log"
  : >"$logfile"
  env AI_BAILIAN_API_KEY="e2e-only-key" \
    APP_AI_CONFIG_ENCRYPTION_KEY="e2e-only-provider-api-key-encryption-key" \
    LOG_PATH="$WORK_DIR/logs-${label}" \
    SERVER_PORT="$APP_PORT" \
    "$@" \
    java -jar "$JAR" \
      --spring.config.additional-location="file:${ROOT}/scripts/e2e/" \
      --spring.profiles.active=e2e \
      >"$logfile" 2>&1 &
  APP_PID=$!
  log "应用已启动: label=$label pid=$APP_PID log=$logfile"
}

wait_ready() {
  local deadline=$((SECONDS + 300))
  while (( SECONDS < deadline )); do
    if ! kill -0 "$APP_PID" 2>/dev/null; then
      fail "应用进程在就绪前退出，日志见 $WORK_DIR"
    fi
    if curl -fsS "http://localhost:${APP_PORT}/actuator/health" 2>/dev/null | grep -q '"status":"UP"'; then
      log "应用就绪: pid=$APP_PID"
      return 0
    fi
    sleep 3
  done
  fail "应用启动超时"
}

# 真实终止：SIGKILL，不给任何优雅停机机会。
kill_app() {
  local label="$1"
  [[ -n "$APP_PID" ]] || fail "没有可终止的应用进程"
  log "kill -9 应用进程: pid=$APP_PID"
  kill -9 "$APP_PID" 2>/dev/null || true
  wait "$APP_PID" 2>/dev/null || true
  sleep 1
  if kill -0 "$APP_PID" 2>/dev/null; then
    fail "kill -9 之后进程仍然存活"
  fi
  # 端口必须真正释放，否则下一次启动会撞端口。
  local deadline=$((SECONDS + 60))
  while (( SECONDS < deadline )); do
    if ! curl -fsS --max-time 2 "http://localhost:${APP_PORT}/actuator/health" >/dev/null 2>&1; then
      log "应用进程已确认退出: label=$label"
      return 0
    fi
    sleep 1
  done
  fail "应用端口 ${APP_PORT} 未在 60 秒内释放"
}

start_blackhole() {
  python3 "$ROOT/scripts/e2e/llm_blackhole.py" "$LLM_PORT" >"$WORK_DIR/blackhole.log" 2>&1 &
  BLACKHOLE_PID=$!
  local deadline=$((SECONDS + 30))
  while (( SECONDS < deadline )); do
    if (echo >"/dev/tcp/127.0.0.1/${LLM_PORT}") 2>/dev/null; then
      log "模型黑洞端口已就绪: $LLM_PORT"
      return 0
    fi
    sleep 1
  done
  fail "模型黑洞端口未就绪: $LLM_PORT"
}

stop_blackhole() {
  [[ -n "$BLACKHOLE_PID" ]] || return 0
  kill -9 "$BLACKHOLE_PID" 2>/dev/null || true
  wait "$BLACKHOLE_PID" 2>/dev/null || true
  BLACKHOLE_PID=""
  log "模型黑洞端口已关闭：后续模型调用会立即失败，便于任务收敛"
}

# ---------------------------------------------------------------- 种子数据

seed_data() {
  local content_file="$WORK_DIR/e2e-original.txt"
  mkdir -p "$WORK_DIR"
  cat >"$content_file" <<'EOF'
1. 请解释数据库索引的作用。
2. 请说明事务的隔离级别有哪些。
EOF
  local sha size key
  sha="$(sha256sum "$content_file" | cut -d' ' -f1)"
  size="$(wc -c <"$content_file" | tr -d ' ')"

  P1_ID="$(psql_q "INSERT INTO practice_papers
      (file_hash, original_filename, uploaded_at, owner_id, source_type, recognition_status,
       analysis_status, input_status, input_task_id, input_upload_attempt_id,
       input_upload_status, input_updated_at, page_count)
      VALUES ('e2e-upload-hash', 'e2e-original.txt', now(), $OWNER_ID, 'TEXT', 'NONE',
              'COMPLETED', 'COMPLETED', 'e2e-task-upload', 'e2e-attempt-upload',
              'UPLOAD_PREPARING', now() - interval '1 hour', 0)
      RETURNING id" | head -n 1 | tr -d '[:space:]')"
  [[ -n "$P1_ID" ]] || fail "种子试卷 P1 创建失败"

  key="papers/${P1_ID}/input/e2e-task-upload/originals/e2e-original.txt"
  psql_q "INSERT INTO paper_input_files (paper_id, seq, storage_key, filename, content_type, size_bytes)
           VALUES ($P1_ID, 1, '$key', 'e2e-original.txt', 'text/plain', $size);
           INSERT INTO paper_input_object_candidates
             (object_key, paper_id, input_task_id, attempt_id, sha256, content_length, verified, created_at)
           VALUES ('$key', $P1_ID, 'e2e-task-upload', 'e2e-attempt-upload', '$sha', $size, false, now());" \
    >/dev/null

  # 对象已经落到存储里，但数据库还停在 UPLOAD_PREPARING —— 典型的"上传完但没标记就被杀"。
  curl -fsS -X PUT --data-binary "@$content_file" \
    "http://localhost:${S3_PORT}/${S3_BUCKET}/${key}" >/dev/null \
    || fail "原始文件写入隔离桶失败"

  P2_ID="$(psql_q "INSERT INTO practice_papers
      (file_hash, original_filename, uploaded_at, owner_id, source_type, recognition_status,
       analysis_status, analysis_task_id, analysis_updated_at, resume_text, input_status,
       input_task_id, input_upload_status, page_count)
      VALUES ('e2e-inflight-hash', 'e2e-inflight.txt', now(), $OWNER_ID, 'TEXT', 'READY',
              'PENDING', 'e2e-task-inflight', now(), '1. 请解释数据库索引的作用。', 'COMPLETED',
              'e2e-task-inflight', 'UPLOADED', 1)
      RETURNING id" | head -n 1 | tr -d '[:space:]')"
  [[ -n "$P2_ID" ]] || fail "种子试卷 P2 创建失败"

  psql_q "INSERT INTO paper_pages (paper_id, page_no, source, status, text_content, has_figure, attempt, updated_at)
           VALUES ($P2_ID, 1, 'TEXT', 'READY', '1. 请解释数据库索引的作用。', false, 0, now());
           INSERT INTO paper_input_routes (input_task_id, paper_id, downstream_type, created_at)
           VALUES ('e2e-task-inflight', $P2_ID, 'EXTRACTION', now());" >/dev/null

  # 向量化链路种子：知识库停在 PROCESSING（模拟任务被强杀），
  # 另有一份本库已发布正式向量和其他知识库的向量，用来确认清理孤儿时不会误伤。
  local kb_file="$WORK_DIR/e2e-kb.txt"
  cat >"$kb_file" <<'EOF'
知识库正文第一段：用于验证向量化链路在被强杀之后的恢复行为。
知识库正文第二段：确认分块与 embedding 调用确实被触发。
EOF
  local kb_size
  local kb_key
  kb_size="$(wc -c <"$kb_file" | tr -d ' ')"
  kb_key="knowledge-bases/e2e-kb.txt"
  KB_ID="$(psql_q "INSERT INTO knowledge_bases
      (file_hash, name, original_filename, uploaded_at, owner_id, visibility, storage_key,
       content_type, file_size, vector_status, vector_attempt_id, vector_job_id, vector_updated_at)
      VALUES ('e2e-kb-hash', 'e2e-kb', 'e2e-kb.txt', now(), $OWNER_ID, 'PRIVATE', '$kb_key',
              'text/plain', $kb_size, 'PENDING', NULL, 'e2e-old-job',
              now() - interval '1 hour')
      RETURNING id" | head -n 1 | tr -d '[:space:]')"
  [[ -n "$KB_ID" ]] || fail "种子知识库创建失败"
  curl -fsS -X PUT --data-binary "@$kb_file" \
    "http://localhost:${S3_PORT}/${S3_BUCKET}/${kb_key}" >/dev/null \
    || fail "知识库原文写入隔离桶失败"
  psql_q "INSERT INTO vector_store (id, content, metadata)
           VALUES (gen_random_uuid(), 'official', json_build_object('kb_id', '$KB_ID'));
           INSERT INTO vector_store (id, content, metadata)
           VALUES (gen_random_uuid(), 'other', json_build_object('kb_id', '999999'));" >/dev/null

  log "种子数据就绪: P1=$P1_ID（上传未标记）, P2=$P2_ID（切题在途目标）, KB=$KB_ID（向量化在途目标）"
}

# ---------------------------------------------------------------- 主流程

main() {
  mkdir -p "$WORK_DIR"
  JAR="$(ls -1 "$ROOT"/app/build/libs/app-*.jar 2>/dev/null | grep -v -- '-plain.jar' | head -n 1 || true)"
  [[ -n "$JAR" ]] || fail "找不到 app bootJar，请先执行 ./gradlew :app:bootJar"
  log "使用构建产物: $JAR"

  assert_isolated
  start_blackhole

  # ---------- 第一次启动：表结构由 Flyway 建好之后，再落种子数据 ----------
  start_app "first" "${APP_FIRST_ENV[@]}"
  wait_ready
  seed_data

  wait_sql "SELECT input_upload_status FROM practice_papers WHERE id = $P1_ID" \
    "UPLOADED" 120 "P1 原文件上传状态"
  assert_eq "$(psql_q "SELECT count(*) FROM paper_input_object_candidates
                    WHERE paper_id = $P1_ID AND verified")" "1" \
    "P1 原文件候选校验通过数"

  wait_sql "SELECT count(*) FROM paper_pages WHERE paper_id = $P1_ID" "1" 180 "P1 发布页数"
  wait_sql "SELECT input_status FROM practice_papers WHERE id = $P1_ID" \
    "COMPLETED" 120 "P1 输入链路状态"

  wait_sql "SELECT analysis_status FROM practice_papers WHERE id = $P2_ID" \
    "PROCESSING" 180 "P2 切题任务在途状态"
  KILLED_ATTEMPT="$(psql_q "SELECT analysis_attempt_id FROM practice_papers WHERE id = $P2_ID")"
  [[ -n "$KILLED_ATTEMPT" ]] || fail "P2 在途任务没有拿到执行权（attempt 为空）"
  log "P2 在途执行权: attempt=$KILLED_ATTEMPT"

  # Link H：等向量化任务被新执行代次接管后，模拟"上一个被强杀的任务留下孤儿临时向量"。
  # 真实场景里这些临时行由被杀死的 worker 写入；CI 内模型不可用写不出来，
  # 因此在接管完成之后直接注入等价的行，语义与真实残留一致。
  wait_attempt_changed "knowledge_bases" "$KB_ID" "e2e-old-attempt" "vector_attempt_id" 240 \
    "KB 向量化任务已换新执行代次（接管完成）"
  assert_eq "$(psql_q "SELECT vector_status FROM knowledge_bases WHERE id = $KB_ID")" \
    "PROCESSING" "KB 向量化任务在途状态"
  sleep 8
  psql_q "INSERT INTO vector_store (id, content, metadata)
           VALUES (gen_random_uuid(), 'orphan',
             json_build_object('kb_id', 'pending:$KB_ID:e2e-old-job', 'kb_target_id', '$KB_ID',
                               'kb_vector_job_id', 'e2e-old-job'));" >/dev/null
  assert_eq "$(orphan_vector_count)" "1" "注入的孤儿临时向量"
  assert_eq "$(official_vector_count)" "1" "本知识库已发布正式向量（注入后）"
  assert_eq "$(other_vector_count)" "1" "其他知识库向量（注入后）"

  # ---------- 真实终止：SIGKILL ----------
  kill_app "first"
  assert_eq "$(psql_q "SELECT analysis_status FROM practice_papers WHERE id = $P2_ID")" \
    "PROCESSING" "被 kill 后 P2 仍停在在途状态（未被错误回滚）"
  assert_eq "$(psql_q "SELECT analysis_attempt_id FROM practice_papers WHERE id = $P2_ID")" \
    "$KILLED_ATTEMPT" "被 kill 后 P2 的执行权保持不变"
  assert_eq "$(orphan_vector_count)" "1" "被 kill 后孤儿临时向量仍在（进程来不及清理）"
  assert_eq "$(official_vector_count)" "1" "被 kill 后本库正式向量仍在"
  assert_eq "$(other_vector_count)" "1" "被 kill 后其他知识库向量仍在"

  # ---------- 第二次启动：恢复调度器回收在途任务 ----------
  stop_blackhole
  start_app "second" "${APP_RESTART_ENV[@]}"
  wait_ready

  wait_sql "SELECT analysis_status FROM practice_papers WHERE id = $P2_ID" \
    "FAILED" 240 "P2 恢复后终态"
  assert_eq "$(psql_q "SELECT coalesce(analysis_attempt_id,'') FROM practice_papers WHERE id = $P2_ID")" \
    "" "P2 恢复后执行权已释放"
  assert_ge "$(psql_q "SELECT analysis_recovery_count FROM practice_papers WHERE id = $P2_ID")" \
    1 "P2 恢复调度器接管次数"
  assert_eq "$(psql_q "SELECT count(*) FROM practice_sessions WHERE analysis_task_id = 'e2e-task-inflight'")" \
    "0" "P2 产生的练习会话数（不得有孤儿/重复会话）"
  assert_eq "$(psql_q "SELECT count(*) FROM paper_pages WHERE paper_id = $P2_ID")" \
    "1" "P2 页数"

  assert_eq "$(psql_q "SELECT count(*) FROM paper_pages WHERE paper_id = $P1_ID")" \
    "1" "P1 页数（恢复与重跑都不得重复发布）"
  assert_eq "$(psql_q "SELECT count(*) FROM paper_input_object_candidates WHERE paper_id = $P1_ID")" \
    "1" "P1 原文件候选对象数"
  assert_eq "$(psql_q "SELECT count(*) FROM practice_sessions WHERE analysis_task_id = 'e2e-task-upload'")" \
    "0" "P1 产生的练习会话数"

  # Link H：重启后新任务接管，孤儿临时向量必须被清掉，且不能误伤正式向量。
  wait_cmd "orphan_vector_count" "0" 240 "重启后孤儿临时向量被清理"
  assert_eq "$(official_vector_count)" "1" "清理孤儿后本库正式向量仍在"
  assert_eq "$(other_vector_count)" "1" "清理孤儿后其他知识库向量仍在"
  assert_ge "$(psql_q "SELECT vector_recovery_count FROM knowledge_bases WHERE id = $KB_ID")" \
    1 "KB 恢复调度器接管次数"

  # ---------- 第三次启动：重启本身不得产生任何重复副作用 ----------
  RECOVERY_BEFORE="$(psql_q "SELECT analysis_recovery_count FROM practice_papers WHERE id = $P2_ID")"
  kill_app "second"
  start_app "third" "${APP_RESTART_ENV[@]}"
  wait_ready
  sleep 20

  assert_eq "$(psql_q "SELECT count(*) FROM paper_pages WHERE paper_id = $P1_ID")" \
    "1" "再次重启后 P1 页数"
  assert_eq "$(psql_q "SELECT count(*) FROM paper_pages WHERE paper_id = $P2_ID")" \
    "1" "再次重启后 P2 页数"
  assert_eq "$(psql_q "SELECT count(*) FROM practice_sessions WHERE analysis_task_id IN
                    ('e2e-task-upload', 'e2e-task-inflight')")" \
    "0" "再次重启后产生的练习会话数"
  assert_eq "$(psql_q "SELECT count(*) FROM paper_input_object_candidates WHERE paper_id = $P1_ID")" \
    "1" "再次重启后 P1 原文件候选对象数"
  assert_eq "$(psql_q "SELECT analysis_recovery_count FROM practice_papers WHERE id = $P2_ID")" \
    "$RECOVERY_BEFORE" "再次重启后 P2 恢复次数（不得重复累加）"
  assert_eq "$(orphan_vector_count)" "0" "再次重启后孤儿临时向量仍为 0"
  assert_eq "$(official_vector_count)" "1" "再次重启后本库正式向量仍在"
  assert_eq "$(other_vector_count)" "1" "再次重启后其他知识库向量仍在"

  kill_app "third"
  stop_blackhole

  log "==================== 恢复 E2E 证据 ===================="
  psql_q "SELECT id AS paper,
                  analysis_status,
                  coalesce(analysis_error,'') AS error,
                  analysis_recovery_count,
                  input_status,
                  input_upload_status,
                  (SELECT count(*) FROM paper_pages p WHERE p.paper_id = practice_papers.id) AS pages,
                  (SELECT count(*) FROM practice_sessions s WHERE s.analysis_task_id IN
                     ('e2e-task-upload', 'e2e-task-inflight')) AS sessions
           FROM practice_papers ORDER BY id" || true
  psql_q "SELECT id AS kb, vector_status, coalesce(vector_error,'') AS error,
                  vector_recovery_count, chunk_count
           FROM knowledge_bases ORDER BY id" || true
  psql_q "SELECT coalesce(metadata->>'kb_id','') AS kb_id,
                  coalesce(metadata->>'kb_vector_job_id','') AS job_id, count(*) AS rows
           FROM vector_store GROUP BY 1, 2 ORDER BY 1" || true
  log "======================================================="
  log "全部断言通过：真实 kill -9 → 重启 → 恢复调度器接管，无重复副作用"
}

trap 'stop_blackhole' EXIT
main

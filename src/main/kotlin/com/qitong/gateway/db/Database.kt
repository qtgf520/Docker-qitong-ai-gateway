package com.qitong.gateway.db

import com.qitong.gateway.model.*
import com.qitong.gateway.weixin.WeixinBot
import java.math.BigDecimal
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.sql.Statement

/**
 * 数据访问层 —— 使用 JDBC + SQLite 对齐原 APP 的 Room 数据库（7表 + users + config + api_keys）
 */
class Database(private val dbPath: String) {
    /** ★ v1.124 供备份模块读取数据库文件路径 */
    fun dbPath(): String = dbPath

    /** ★ v1.124 JDBC URL（备份用） */
    fun jdbcUrl(): String = "jdbc:sqlite:$dbPath"

    @Volatile
    private var connRef: Connection? = null

    private val conn: Connection
        get() {
            connRef?.let { return it }
            synchronized(this) {
                connRef?.let { return it }
                Class.forName("org.sqlite.JDBC")
                val c = DriverManager.getConnection("jdbc:sqlite:$dbPath")
                c.createStatement().use { st ->
                    st.execute("PRAGMA journal_mode=WAL")
                    st.execute("PRAGMA foreign_keys=ON")
                }
                connRef = c
                return c
            }
        }

    init {
        ensureKbVecTable()
        ensureChannelTable()
        createTables()
        seedDefaults()
    }

    fun close() {
        synchronized(this) {
            connRef?.let { runCatching { it.close() } }
            connRef = null
        }
    }

    /** 建表（对齐原APP Room 实体 + 新增 users/config/api_keys） */
    private fun createTables() {
        conn.createStatement().use { st ->
            // 服务商
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS providers (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    name TEXT NOT NULL,
                    type TEXT NOT NULL,
                    base_url TEXT NOT NULL,
                    port TEXT NOT NULL DEFAULT '',
                    api_key TEXT,
                    is_enabled INTEGER NOT NULL DEFAULT 1,
                    order_index INTEGER NOT NULL DEFAULT 0,
                    chat_path TEXT,
                    supports_system_role INTEGER NOT NULL DEFAULT 0,
                    custom_id TEXT NOT NULL DEFAULT ''
                )"""
            )
            // 模型
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS models (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    provider_id INTEGER NOT NULL,
                    model_id TEXT NOT NULL,
                    display_name TEXT NOT NULL,
                    is_default INTEGER NOT NULL DEFAULT 0,
                    sync_status TEXT NOT NULL DEFAULT 'Pending',
                    is_enabled INTEGER NOT NULL DEFAULT 1,
                    custom_alias TEXT NOT NULL DEFAULT '',
                    use_proxy INTEGER NOT NULL DEFAULT 1,
                    context_window INTEGER NOT NULL DEFAULT 4096,
                    supports_vision INTEGER NOT NULL DEFAULT 0,
                    supports_audio INTEGER NOT NULL DEFAULT 0,
                    supports_video INTEGER NOT NULL DEFAULT 0,
                    supports_tool INTEGER NOT NULL DEFAULT 0,
                    weight INTEGER NOT NULL DEFAULT 50,
                    FOREIGN KEY(provider_id) REFERENCES providers(id) ON DELETE CASCADE
                )"""
            )
            // 会话
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS conversations (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    title TEXT NOT NULL DEFAULT '新对话',
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL,
                    user_id INTEGER
                )"""
            )
            // 聊天消息
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS chat_messages (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    conversation_id INTEGER NOT NULL,
                    role TEXT NOT NULL,
                    content TEXT NOT NULL,
                    model_id TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL,
                    parent_id INTEGER NOT NULL DEFAULT 0,
                    FOREIGN KEY(conversation_id) REFERENCES conversations(id) ON DELETE CASCADE
                )"""
            )
            // ★ v86 旧库迁移：补 parent_id 列（树形对话分支：分叉/重生成基点）
            runCatching { st.executeUpdate("ALTER TABLE chat_messages ADD COLUMN parent_id INTEGER NOT NULL DEFAULT 0") }
            // 用量统计
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS token_usage (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    model_key TEXT NOT NULL,
                    model_name TEXT NOT NULL DEFAULT '',
                    provider_id INTEGER NOT NULL DEFAULT 0,
                    prompt_tokens INTEGER NOT NULL DEFAULT 0,
                    completion_tokens INTEGER NOT NULL DEFAULT 0,
                    total_tokens INTEGER NOT NULL DEFAULT 0,
                    upload_bytes INTEGER NOT NULL DEFAULT 0,
                    download_bytes INTEGER NOT NULL DEFAULT 0,
                    api_key_label TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL
                )"""
            )
            // 余额账单（充值/扣费/返佣流水，用户可查）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS balance_log (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    user_id INTEGER NOT NULL,
                    type TEXT NOT NULL,
                    amount REAL NOT NULL DEFAULT 0,
                    balance_after REAL NOT NULL DEFAULT 0,
                    remark TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL
                )"""
            )
            // 测速历史
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS speed_history (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    model_key TEXT NOT NULL,
                    model_name TEXT NOT NULL,
                    provider_id INTEGER NOT NULL,
                    ttft_ms INTEGER NOT NULL,
                    tps REAL NOT NULL,
                    total_ms INTEGER NOT NULL,
                    success INTEGER NOT NULL,
                    measured_at INTEGER NOT NULL,
                    channel_mask INTEGER NOT NULL DEFAULT 0
                )"""
            )
            // 路由规则
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS routing_rule (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    name TEXT NOT NULL,
                    enabled INTEGER NOT NULL DEFAULT 1,
                    priority INTEGER NOT NULL DEFAULT 0,
                    path_pattern TEXT NOT NULL DEFAULT '',
                    model_pattern TEXT NOT NULL DEFAULT '',
                    api_key_pattern TEXT NOT NULL DEFAULT '',
                    provider_id INTEGER,
                    target_model_key TEXT NOT NULL DEFAULT '',
                    action TEXT NOT NULL DEFAULT 'route',
                    block_message TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL
                )"""
            )
            // 后台用户（新增）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS users (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    username TEXT NOT NULL UNIQUE,
                    password_hash TEXT NOT NULL,
                    role TEXT NOT NULL DEFAULT 'admin',
                    display_name TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL,
                    last_login_at INTEGER NOT NULL DEFAULT 0,
                    quota_limit INTEGER NOT NULL DEFAULT 0,
                    quota_used INTEGER NOT NULL DEFAULT 0,
                    bind_models TEXT NOT NULL DEFAULT '[]'
                )"""
            )
            // 兼容旧库：补齐 owner_id（0=系统资源，>0=用户私有）与权限列
            try { st.executeUpdate("ALTER TABLE providers ADD COLUMN owner_id INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE providers ADD COLUMN is_public INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
            // ★ v1.299 服务商级高级配置
            try { st.executeUpdate("ALTER TABLE providers ADD COLUMN context_len INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE providers ADD COLUMN max_context_len INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE providers ADD COLUMN gen_params TEXT NOT NULL DEFAULT ''") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE providers ADD COLUMN rate_limit_rpm INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE providers ADD COLUMN max_concurrency INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE providers ADD COLUMN key_pool_enabled INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE providers ADD COLUMN key_pool TEXT NOT NULL DEFAULT ''") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE models ADD COLUMN owner_id INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE models ADD COLUMN is_public INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE models ADD COLUMN price REAL NOT NULL DEFAULT 0") } catch (_: Exception) {}
            // ★ v1.105 模型授权用户（JSON数组：被授权可单独使用该定制模型的用户ID列表；配合公用/私有实现"定制给某些人+独立收费+共享"）
            try { st.executeUpdate("ALTER TABLE models ADD COLUMN authorized_users TEXT NOT NULL DEFAULT '[]'") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE models ADD COLUMN supports_vision INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE models ADD COLUMN supports_audio INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE models ADD COLUMN supports_video INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE speed_history ADD COLUMN channel_mask INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE models ADD COLUMN weight INTEGER NOT NULL DEFAULT 50") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE routing_rule ADD COLUMN owner_id INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE api_keys ADD COLUMN owner_id INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE users ADD COLUMN permissions TEXT NOT NULL DEFAULT '[]'") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE users ADD COLUMN balance REAL NOT NULL DEFAULT 0") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE users ADD COLUMN total_recharge REAL NOT NULL DEFAULT 0") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE users ADD COLUMN inviter_id INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE users ADD COLUMN invite_code TEXT NOT NULL DEFAULT ''") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE users ADD COLUMN commission_rate REAL NOT NULL DEFAULT 0.1") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE users ADD COLUMN email TEXT NOT NULL DEFAULT ''") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE users ADD COLUMN notify_enabled INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE users ADD COLUMN plan TEXT NOT NULL DEFAULT 'free'") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE users ADD COLUMN plan_expire_at INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE users ADD COLUMN totp_secret TEXT NOT NULL DEFAULT ''") } catch (_: Exception) {}

            // ══════════════════════════════════════════════════════════════
            // ★ v1.311 P0-2 数据归属迁移（六表补 user_id）
            //
            // 背景：qq_bots / weixin_bots / mp_bots / scheduled_tasks /
            //       mcp_configs / chat_messages 六张表原先没有属主列，
            //       导致「每个用户独有配置」在数据层不成立。
            //       注：providers / api_keys / skills / models / routing_rule
            //       早在 v1.173 起已用 owner_id 表达属主（0=全局），本版沿用，
            //       不再重复加 user_id 列，避免同一张表两套语义。
            //
            // 语义：0 = 全局资源（管理员所有，普通用户可读不可写）
            //       N = 用户 N 私有
            //       NULL（仅 chat_messages）= 历史公共行
            // ══════════════════════════════════════════════════════════════
            try { st.executeUpdate("ALTER TABLE qq_bots ADD COLUMN user_id INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE weixin_bots ADD COLUMN user_id INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE mp_bots ADD COLUMN user_id INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE scheduled_tasks ADD COLUMN user_id INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE mcp_configs ADD COLUMN user_id INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE chat_messages ADD COLUMN user_id INTEGER") } catch (_: Exception) {}

            // chat_messages 历史数据回填：从所属会话继承（★ 这句不能省，否则老聊天记录全变公共可读）
            try {
                st.executeUpdate(
                    """UPDATE chat_messages
                       SET user_id = (SELECT c.user_id FROM conversations c WHERE c.id = chat_messages.conversation_id)
                       WHERE user_id IS NULL
                         AND EXISTS (SELECT 1 FROM conversations c WHERE c.id = chat_messages.conversation_id AND c.user_id IS NOT NULL)"""
                )
            } catch (_: Exception) {}

            // 索引（读写层都要走，必须建）
            runCatching { st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_qqbots_user ON qq_bots(user_id)") }
            runCatching { st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_weixinbots_user ON weixin_bots(user_id)") }
            runCatching { st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_mpbots_user ON mp_bots(user_id)") }
            runCatching { st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_schedtasks_user ON scheduled_tasks(user_id)") }
            runCatching { st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_mcpconfigs_user ON mcp_configs(user_id)") }
            runCatching { st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_chatmsg_conv_user ON chat_messages(conversation_id, user_id)") }
            runCatching { st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_gwconfig_key ON gateway_config(key)") }

            // ★ v1.143 充值卡密表：管理员生成卡密，用户兑换充值
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS recharge_cards (
                    code TEXT PRIMARY KEY,
                    amount REAL NOT NULL DEFAULT 0,
                    batch TEXT NOT NULL DEFAULT '',
                    used_by INTEGER NOT NULL DEFAULT 0,
                    used_at INTEGER NOT NULL DEFAULT 0,
                    created_by INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL
                )"""
            )
            // ★ v1.299 卡密支持「模型额度卡」类型：kind=balance(充值) | model_quota(模型额度)
            try { st.executeUpdate("ALTER TABLE recharge_cards ADD COLUMN kind TEXT NOT NULL DEFAULT 'balance'") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE recharge_cards ADD COLUMN model_id TEXT NOT NULL DEFAULT ''") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE recharge_cards ADD COLUMN provider_id INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE recharge_cards ADD COLUMN quota_tokens INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE recharge_cards ADD COLUMN valid_days INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE token_usage ADD COLUMN user_id INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE token_usage ADD COLUMN cost REAL NOT NULL DEFAULT 0") } catch (_: Exception) {}

            // ★ v1.146 套餐定义表（管理员可自定义增删改；用户可预览价格与介绍）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS plan_defs (
                    code TEXT PRIMARY KEY,
                    name TEXT NOT NULL DEFAULT '',
                    price REAL NOT NULL DEFAULT 0,
                    months INTEGER NOT NULL DEFAULT 1,
                    quota_limit INTEGER NOT NULL DEFAULT 0,
                    rate_qps INTEGER NOT NULL DEFAULT 60,
                    rate_daily INTEGER NOT NULL DEFAULT 10000,
                    intro TEXT NOT NULL DEFAULT '',
                    sort INTEGER NOT NULL DEFAULT 0,
                    enabled INTEGER NOT NULL DEFAULT 1,
                    builtin INTEGER NOT NULL DEFAULT 0,
                    updated_at INTEGER NOT NULL
                )"""
            )
            // ★ v1.166 模型自定义价格表（管理员可增删改；计费时优先读此表，未收录回退内置 PricingTable）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS model_prices (
                    model_id TEXT PRIMARY KEY,
                    input_price REAL NOT NULL DEFAULT 0,
                    output_price REAL NOT NULL DEFAULT 0,
                    updated_at INTEGER NOT NULL
                )"""
            )
            // ★ v1.166 模型映射（外部请求名 -> 内部模型Key有序列表，按序故障转移）
            // ★ v1.170 增加 owner_id：0=管理员全局映射（所有用户可见）；>0=用户自己的映射（仅该用户可见可用）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS model_mappings (
                    alias TEXT PRIMARY KEY,
                    targets TEXT NOT NULL,
                    enabled INTEGER NOT NULL DEFAULT 1,
                    owner_id INTEGER NOT NULL DEFAULT 0,
                    updated_at INTEGER NOT NULL
                )"""
            )
            // ★ v1.170 兼容老表：无 owner_id 列则补（存量映射视为全局 owner_id=0，管理员专用）
            try { st.executeUpdate("ALTER TABLE model_mappings ADD COLUMN owner_id INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
            // ★ v1.166 表达式计费规则（条件命中 → 覆盖价或倍率；时段格式 HH:mm-HH:mm）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS pricing_rules (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    name TEXT NOT NULL,
                    model_pattern TEXT NOT NULL DEFAULT '',
                    role TEXT NOT NULL DEFAULT '',
                    time_range TEXT NOT NULL DEFAULT '',
                    price REAL NOT NULL DEFAULT -1,
                    multiplier REAL NOT NULL DEFAULT 1.0,
                    enabled INTEGER NOT NULL DEFAULT 1,
                    updated_at INTEGER NOT NULL
                )"""
            )
            // ★ v1.146 内置五档套餐种子（仅首次初始化，INSERT OR IGNORE 不覆盖管理员修改）
            // ★ v1.166 渠道分组（用户选组不选具体模型；组名如 fast/stable/cheap）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS channel_groups (
                    name TEXT PRIMARY KEY,
                    description TEXT NOT NULL DEFAULT '',
                    updated_at INTEGER NOT NULL
                )"""
            )
            runCatching { st.executeUpdate("ALTER TABLE models ADD COLUMN channel_group TEXT NOT NULL DEFAULT ''") }
            runCatching {
                val defs = listOf(
                    listOf("free", "免费版", 0.0, 1, 100000L, 30, 3000, "体验版：10 万 token 额度，QPS 30，适合试用", 1, 1),
                    listOf("quota", "额度版", 29.0, 1, 10000000L, 120, 20000, "额度版：1000 万 token/月，QPS 120，日限 2 万次", 2, 1),
                    listOf("subscription", "订阅版", 99.0, 1, 50000000L, 300, 100000, "订阅版：5000 万 token/月，QPS 300，日限 10 万次", 3, 1),
                    listOf("agent", "代理版", 199.0, 1, 20000000L, 200, 50000, "代理版：2000 万 token/月，含分销返佣权益", 4, 1),
                    listOf("business", "商业版", 499.0, 1, 0L, 0, 0, "商业版：不限额度、不限速，全部模型解锁", 5, 1)
                )
                for (d in defs) {
                    val cnt = query("SELECT code FROM plan_defs WHERE code=?", d[0])
                    if (cnt.isEmpty()) {
                        stmt("INSERT INTO plan_defs (code,name,price,months,quota_limit,rate_qps,rate_daily,intro,sort,enabled,builtin,updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                            d[0], d[1], d[2] as Double, d[3] as Int, d[4] as Long, d[5] as Int, d[6] as Int, d[7], d[8] as Int, d[9] as Int, 1, System.currentTimeMillis())
                    }
                }
            }
            // 人格配置表（对齐原APP人设系统）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS persona (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    user_id INTEGER NOT NULL DEFAULT 0,
                    name TEXT NOT NULL DEFAULT '',
                    age TEXT NOT NULL DEFAULT '',
                    personality TEXT NOT NULL DEFAULT '',
                    tone TEXT NOT NULL DEFAULT '',
                    background TEXT NOT NULL DEFAULT '',
                    openness REAL NOT NULL DEFAULT 0.5,
                    conscientiousness REAL NOT NULL DEFAULT 0.5,
                    extraversion REAL NOT NULL DEFAULT 0.5,
                    agreeableness REAL NOT NULL DEFAULT 0.5,
                    neuroticism REAL NOT NULL DEFAULT 0.5,
                    memory_enabled INTEGER NOT NULL DEFAULT 1,
                    updated_at INTEGER NOT NULL
                )"""
            )
            // 网关配置（替代 SharedPreferences）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS gateway_config (
                    key TEXT PRIMARY KEY,
                    value TEXT NOT NULL DEFAULT ''
                )"""
            )
            // API密钥（替代 KeyManager 的SP存储）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS api_keys (
                    key TEXT PRIMARY KEY,
                    label TEXT NOT NULL DEFAULT '',
                    enabled INTEGER NOT NULL DEFAULT 1,
                    allowed_models TEXT NOT NULL DEFAULT '[]',
                    qtai_sj_access INTEGER NOT NULL DEFAULT 1,
                    created_at INTEGER NOT NULL
                )"""
            )
            // 登录会话（7天免登录）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS sessions (
                    token TEXT PRIMARY KEY,
                    user_id INTEGER NOT NULL,
                    expires_at INTEGER NOT NULL
                )"""
            )
            // 大脑记忆（按用户隔离，对齐原APP BrainMemoryManager）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS brain_memory (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    user_id INTEGER NOT NULL DEFAULT 0,
                    title TEXT NOT NULL DEFAULT '',
                    content TEXT NOT NULL DEFAULT '',
                    type TEXT NOT NULL DEFAULT 'short',
                    emotion TEXT NOT NULL DEFAULT 'neutral',
                    importance INTEGER NOT NULL DEFAULT 5,
                    timestamp INTEGER NOT NULL,
                    access_count INTEGER NOT NULL DEFAULT 0,
                    source TEXT NOT NULL DEFAULT 'chat',
                    tags TEXT NOT NULL DEFAULT '',
                    model_id TEXT NOT NULL DEFAULT ''
                )"""
            )
            // ★ v1.166 滚动摘要表（对齐大脑模块建议3：原文堆叠改结构化摘要，token 降一个数量级）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS memory_summary (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    user_id INTEGER NOT NULL DEFAULT 0,
                    content TEXT NOT NULL DEFAULT '',
                    tags TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL
                )"""
            )
            // 记忆配置（每用户一条，含模型独立记忆开关，对齐原APP MemoryConfig）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS memory_config (
                    user_id INTEGER PRIMARY KEY,
                    enabled INTEGER NOT NULL DEFAULT 1,
                    save_mode TEXT NOT NULL DEFAULT 'normal',
                    empathy_level INTEGER NOT NULL DEFAULT 8,
                    thinking_depth INTEGER NOT NULL DEFAULT 3,
                    catchphrases TEXT NOT NULL DEFAULT '',
                    forbidden_words TEXT NOT NULL DEFAULT '',
                    expertise TEXT NOT NULL DEFAULT '全栈通用',
                    communication_style TEXT NOT NULL DEFAULT '自然亲切、像朋友聊天',
                    model_independent INTEGER NOT NULL DEFAULT 0,
                    updated_at INTEGER NOT NULL
                )"""
            )
            // 公告（管理员发布，首页顶部展示）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS announcements (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    title TEXT NOT NULL DEFAULT '',
                    content TEXT NOT NULL DEFAULT '',
                    author_id INTEGER NOT NULL DEFAULT 0,
                    is_pinned INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL
                )"""
            )
            // ★ v1.194 知识库（RAG：多库管理 + 文档分块 + BM25 检索 + Agent 注入）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS kb_bases (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    name TEXT NOT NULL,
                    description TEXT NOT NULL DEFAULT '',
                    owner_id INTEGER NOT NULL DEFAULT 0,     -- 0=全局(管理员)，>0=用户私有
                    is_public INTEGER NOT NULL DEFAULT 0,     -- 公开=所有用户可见可用
                    doc_count INTEGER NOT NULL DEFAULT 0,
                    chunk_count INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL
                )"""
            )
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS kb_docs (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    kb_id INTEGER NOT NULL,
                    title TEXT NOT NULL DEFAULT '',
                    file_name TEXT NOT NULL DEFAULT '',
                    file_size INTEGER NOT NULL DEFAULT 0,
                    chunk_count INTEGER NOT NULL DEFAULT 0,
                    status TEXT NOT NULL DEFAULT 'ok',       -- ok/failed
                    error TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL
                )"""
            )
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS kb_chunks (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    kb_id INTEGER NOT NULL,
                    doc_id INTEGER NOT NULL DEFAULT 0,
                    chunk_index INTEGER NOT NULL DEFAULT 0,
                    content TEXT NOT NULL,
                    tokens INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL
                )"""
            )
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_kb_chunks_kb ON kb_chunks(kb_id)")
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_kb_docs_kb ON kb_docs(kb_id)")
            // 工单（用户可提交，管理员可反馈，聊天式）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS tickets (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    user_id INTEGER NOT NULL,
                    title TEXT NOT NULL DEFAULT '',
                    status TEXT NOT NULL DEFAULT 'open',
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL,
                    closed_at INTEGER NOT NULL DEFAULT 0
                )"""
            )
            // 工单消息（跟聊天一样）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS ticket_messages (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    ticket_id INTEGER NOT NULL,
                    sender_id INTEGER NOT NULL,
                    role TEXT NOT NULL DEFAULT 'user',
                    content TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL,
                    FOREIGN KEY(ticket_id) REFERENCES tickets(id) ON DELETE CASCADE
                )"""
            )
            // 操作日志（管理员查看全部，用户看自己的）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS op_logs (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    user_id INTEGER NOT NULL DEFAULT 0,
                    username TEXT NOT NULL DEFAULT '',
                    action TEXT NOT NULL DEFAULT '',
                    detail TEXT NOT NULL DEFAULT '',
                    ip TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL
                )"""
            )
            // 登录日志（宝塔风格：登录IP/成功失败/时间，所有用户独立可见）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS login_logs (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    user_id INTEGER NOT NULL DEFAULT 0,
                    username TEXT NOT NULL DEFAULT '',
                    success INTEGER NOT NULL DEFAULT 1,
                    ip TEXT NOT NULL DEFAULT '',
                    detail TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL
                )"""
            )
            // QQ 开放平台机器人（多号管理）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS qq_bots (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    appid TEXT NOT NULL UNIQUE,
                    token TEXT NOT NULL,
                    app_secret TEXT NOT NULL DEFAULT '',
                    use_sandbox INTEGER NOT NULL DEFAULT 0,
                    name TEXT NOT NULL DEFAULT '',
                    bot_openid TEXT NOT NULL DEFAULT '',
                    enabled INTEGER NOT NULL DEFAULT 1,
                    ai_model TEXT NOT NULL DEFAULT 'qtai-sj',
                    system_prompt TEXT NOT NULL DEFAULT '',
                    welcome TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL
                )"""
            )
            // 旧库迁移：补 app_secret / use_sandbox 列（已存在则忽略）
            runCatching { st.executeUpdate("ALTER TABLE qq_bots ADD COLUMN app_secret TEXT NOT NULL DEFAULT ''") }
            runCatching { st.executeUpdate("ALTER TABLE qq_bots ADD COLUMN use_sandbox INTEGER NOT NULL DEFAULT 0") }
            // ★ v1.219 机器人自身 openid 持久化（握手 READY 写入；入站@精确匹配用）平滑升级
            runCatching { st.executeUpdate("ALTER TABLE qq_bots ADD COLUMN bot_openid TEXT NOT NULL DEFAULT ''") }
            // ★ v69 微信 ilink 机器人（多号管理，对齐 qq_bots）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS weixin_bots (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    name TEXT NOT NULL DEFAULT '',
                    bot_token TEXT NOT NULL DEFAULT '',
                    ilink_bot_id TEXT NOT NULL DEFAULT '',
                    enabled INTEGER NOT NULL DEFAULT 1,
                    ai_model TEXT NOT NULL DEFAULT 'qtai-sj',
                    system_prompt TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL
                )"""
            )
            // ★ v69 微信用户绑定
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS weixin_user_bindings (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    wx_openid TEXT NOT NULL,
                    display_name TEXT NOT NULL DEFAULT '',
                    bound_user_id INTEGER NOT NULL DEFAULT 0,
                    perm_level INTEGER NOT NULL DEFAULT 1,
                    perm_flags TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL
                )"""
            )
            // ★ v69 微信运行日志（对齐 qq_logs）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS weixin_logs (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    bot_id INTEGER NOT NULL DEFAULT 0,
                    wx_openid TEXT NOT NULL DEFAULT '',
                    type TEXT NOT NULL DEFAULT '',
                    content TEXT NOT NULL DEFAULT '',
                    latency_ms INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL
                )"""
            )
            // ★ v1.193 微信公众号（webhook 回调模式，多公众号管理，对齐 qq_bots/weixin_bots 风格）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS mp_bots (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    name TEXT NOT NULL DEFAULT '',
                    appid TEXT NOT NULL DEFAULT '',
                    app_secret TEXT NOT NULL DEFAULT '',
                    token TEXT NOT NULL DEFAULT '',
                    encoding_aes_key TEXT NOT NULL DEFAULT '',
                    encrypt_mode TEXT NOT NULL DEFAULT 'plain',   -- plain / compatible / safe
                    enabled INTEGER NOT NULL DEFAULT 1,
                    ai_model TEXT NOT NULL DEFAULT 'qtai-sj',
                    system_prompt TEXT NOT NULL DEFAULT '',
                    welcome TEXT NOT NULL DEFAULT '',
                    ai_enabled INTEGER NOT NULL DEFAULT 1,        -- 关键词未命中时是否走 AI 智能回答
                    keyword_enabled INTEGER NOT NULL DEFAULT 1,   -- 关键词回答总开关
                    default_reply TEXT NOT NULL DEFAULT '',
                    bind_account_id INTEGER NOT NULL DEFAULT 0,   -- 绑定网关账号(公众号粉丝默认身份)
                    created_at INTEGER NOT NULL
                )"""
            )
            // ★ v1.193 公众号关键词规则（每公众号独立：触发词 -> 固定回复/AI，对齐 qq_commands 风格）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS mp_keywords (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    bot_id INTEGER NOT NULL DEFAULT 0,
                    trigger TEXT NOT NULL DEFAULT '',
                    match_type TEXT NOT NULL DEFAULT 'contains',  -- exact/contains/regex
                    action TEXT NOT NULL DEFAULT 'reply',         -- reply 固定回复 / ai 智能回答 / none 忽略
                    content TEXT NOT NULL DEFAULT '',
                    enabled INTEGER NOT NULL DEFAULT 1,
                    created_at INTEGER NOT NULL
                )"""
            )
            // ★ v1.193 公众号粉丝 openid 绑定网关账号（对齐 weixin_user_bindings：权限/余额/用量）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS mp_fans (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    bot_id INTEGER NOT NULL DEFAULT 0,
                    openid TEXT NOT NULL,
                    display_name TEXT NOT NULL DEFAULT '',
                    bound_user_id INTEGER NOT NULL DEFAULT 0,
                    perm_level INTEGER NOT NULL DEFAULT 1,
                    created_at INTEGER NOT NULL,
                    UNIQUE(bot_id, openid)
                )"""
            )
            // ★ v1.193 公众号运行日志（对齐 weixin_logs）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS mp_logs (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    bot_id INTEGER NOT NULL DEFAULT 0,
                    openid TEXT NOT NULL DEFAULT '',
                    type TEXT NOT NULL DEFAULT '',
                    content TEXT NOT NULL DEFAULT '',
                    latency_ms INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL
                )"""
            )
            // ★ v1.218 统一消息记录中心（QQ/微信/公众号 三渠道收发全量留存，后台可查；消息历史思路自研）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS platform_messages (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    channel TEXT NOT NULL DEFAULT 'qq',
                    bot_id INTEGER NOT NULL DEFAULT 0,
                    openid TEXT NOT NULL DEFAULT '',
                    group_openid TEXT NOT NULL DEFAULT '',
                    direction TEXT NOT NULL DEFAULT 'in',
                    content TEXT NOT NULL DEFAULT '',
                    model TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL
                )"""
            )
            try { st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_pmsg_channel ON platform_messages(channel, created_at)") } catch (_: Exception) {}
            // QQ 群配置（按群 openid 隔离：AI开关/欢迎语/人格覆盖）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS qq_groups (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    group_openid TEXT NOT NULL,
                    bot_appid TEXT NOT NULL DEFAULT '',
                    ai_enabled INTEGER NOT NULL DEFAULT 1,
                    welcome_enabled INTEGER NOT NULL DEFAULT 1,
                    greeting TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL
                )"""
            )
            try { st.executeUpdate("CREATE UNIQUE INDEX IF NOT EXISTS idx_qq_groups_openid ON qq_groups(group_openid)") } catch (_: Exception) {}
            // 旧库迁移：补群管权限开关（禁言/踢人/管理，管理员可对单个群开/关）
            runCatching { st.executeUpdate("ALTER TABLE qq_groups ADD COLUMN admin_mute INTEGER NOT NULL DEFAULT 1") }
            runCatching { st.executeUpdate("ALTER TABLE qq_groups ADD COLUMN admin_kick INTEGER NOT NULL DEFAULT 1") }
            runCatching { st.executeUpdate("ALTER TABLE qq_groups ADD COLUMN admin_manage INTEGER NOT NULL DEFAULT 1") }
            runCatching { st.executeUpdate("ALTER TABLE qq_groups ADD COLUMN group_name TEXT NOT NULL DEFAULT ''") }
            // 群专属提示词（每群可独立 system prompt，覆盖机器人默认人设）
            runCatching { st.executeUpdate("ALTER TABLE qq_groups ADD COLUMN group_prompt TEXT NOT NULL DEFAULT ''") }
            // 卡片模式（0=文本 1=卡片markdown，群内发「切换卡片/切换文本」切换）
            runCatching { st.executeUpdate("ALTER TABLE qq_groups ADD COLUMN card_mode INTEGER NOT NULL DEFAULT 0") }
            // QQ 插件/自定义指令（命令式指令风格：触发器 -> 回复/HTTP/AI）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS qq_commands (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    name TEXT NOT NULL DEFAULT '',
                    trigger TEXT NOT NULL DEFAULT '',
                    match_type TEXT NOT NULL DEFAULT 'exact',
                    action TEXT NOT NULL DEFAULT 'reply',
                    content TEXT NOT NULL DEFAULT '',
                    enabled INTEGER NOT NULL DEFAULT 1,
                    cooldown INTEGER NOT NULL DEFAULT 5,
                    priority INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL
                )"""
            )
            // QQ 插件包（上传压缩包安装的独立插件：名字/描述/菜单/版本）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS qq_plugins (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    name TEXT NOT NULL UNIQUE,
                    description TEXT NOT NULL DEFAULT '',
                    version TEXT NOT NULL DEFAULT '1.0.0',
                    menu TEXT NOT NULL DEFAULT '',
                    author TEXT NOT NULL DEFAULT '',
                    enabled INTEGER NOT NULL DEFAULT 1,
                    created_at INTEGER NOT NULL
                )"""
            )
            // QQ 用户绑定（独立用户隔离：人设覆盖/AI开关/累计消息 + 权限控制）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS qq_user_bindings (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    qq_openid TEXT NOT NULL,
                    display_name TEXT NOT NULL DEFAULT '',
                    persona TEXT NOT NULL DEFAULT '',
                    ai_enabled INTEGER NOT NULL DEFAULT 1,
                    total_messages INTEGER NOT NULL DEFAULT 0,
                    last_active_at INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL,
                    perm_level INTEGER NOT NULL DEFAULT 1,
                    perm_flags TEXT NOT NULL DEFAULT ''
                )"""
            )
            // 旧库迁移：补权限列（已存在则忽略）
            runCatching { st.executeUpdate("ALTER TABLE qq_user_bindings ADD COLUMN perm_level INTEGER NOT NULL DEFAULT 1") }
            runCatching { st.executeUpdate("ALTER TABLE qq_user_bindings ADD COLUMN perm_flags TEXT NOT NULL DEFAULT ''") }
            // v50：QQ 用户绑定网关账号（私发账号密码远程绑定，bound_user_id=users.id，0=未绑定）
            runCatching { st.executeUpdate("ALTER TABLE qq_user_bindings ADD COLUMN bound_user_id INTEGER NOT NULL DEFAULT 0") }
            // 群隔离：每个用户记录来自哪个群（好友私聊=空），同一 openid 在不同群独立管理
            runCatching { st.executeUpdate("ALTER TABLE qq_user_bindings ADD COLUMN group_openid TEXT NOT NULL DEFAULT ''") }
            runCatching { st.executeUpdate("ALTER TABLE qq_user_bindings ADD COLUMN qq_nick TEXT NOT NULL DEFAULT ''") }
            try { st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_qq_user_group ON qq_user_bindings(group_openid)") } catch (_: Exception) {}
            try { st.executeUpdate("CREATE UNIQUE INDEX IF NOT EXISTS idx_qq_user_openid ON qq_user_bindings(qq_openid)") } catch (_: Exception) {}
            // 技能库（对齐"技能 = 可执行动作"，支持自定义技能：触发器 -> SkillExecutor编码 / 终端命令 / HTTP / 大模型）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS skills (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    name TEXT NOT NULL DEFAULT '',
                    trigger TEXT NOT NULL DEFAULT '',
                    match_type TEXT NOT NULL DEFAULT 'exact',
                    action TEXT NOT NULL DEFAULT 'skill',
                    content TEXT NOT NULL DEFAULT '',
                    enabled INTEGER NOT NULL DEFAULT 1,
                    owner_id INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL
                )"""
            )
            // MCP 服务器对接（独立管理：名称/地址/类型/启停）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS mcp_configs (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    name TEXT NOT NULL DEFAULT '',
                    server_type TEXT NOT NULL DEFAULT 'http',
                    url TEXT NOT NULL DEFAULT '',
                    auth_token TEXT NOT NULL DEFAULT '',
                    enabled INTEGER NOT NULL DEFAULT 1,
                    created_at INTEGER NOT NULL
                )"""
            )
            // ★ v1.318.13 MCP 授权令牌（用户 6 位授权码 → 外部 Agent 凭此以该身份调用网关 MCP）
            //   语义：code 6 位数字，owner_id 归属用户，label 备注（如「Claude Desktop」），
            //        enabled 启用态，last_used_at 最近使用，created_at 创建时间。
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS mcp_tokens (
                    code TEXT PRIMARY KEY,
                    owner_id INTEGER NOT NULL DEFAULT 0,
                    label TEXT NOT NULL DEFAULT '',
                    enabled INTEGER NOT NULL DEFAULT 1,
                    last_used_at INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL DEFAULT 0
                )"""
            )
            // ★ v1.318.15 代理配置表（HTTP/HTTPS/SOCKS5）
            //   一个代理可绑定多个服务商（bind_providers 存逗号分隔的 provider id），
            //   命中绑定的服务商请求自动走该代理；多个代理命中时按 id 升序取第一个启用项。
            //   密钥字段 password 属敏感信息，接口返回时一律脱敏。
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS proxy_profiles (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    name TEXT NOT NULL DEFAULT '',
                    type TEXT NOT NULL DEFAULT 'HTTP',
                    host TEXT NOT NULL DEFAULT '',
                    port INTEGER NOT NULL DEFAULT 0,
                    username TEXT NOT NULL DEFAULT '',
                    password TEXT NOT NULL DEFAULT '',
                    enabled INTEGER NOT NULL DEFAULT 1,
                    bind_providers TEXT NOT NULL DEFAULT '',
                    remark TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL DEFAULT 0
                )"""
            )
            // 工作流（可做任何事的自动化：触发条件 -> 动作序列，qtai-sj 可创建/修改/执行）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS workflows (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    name TEXT NOT NULL DEFAULT '',
                    description TEXT NOT NULL DEFAULT '',
                    trigger_type TEXT NOT NULL DEFAULT 'manual',
                    trigger_text TEXT NOT NULL DEFAULT '',
                    steps TEXT NOT NULL DEFAULT '[]',
                    enabled INTEGER NOT NULL DEFAULT 1,
                    owner_id INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL
                )"""
            )
            // 群级自动化（单群自定义提醒/自动化任务：按群 openid 独立）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS qq_group_automation (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    group_openid TEXT NOT NULL,
                    name TEXT NOT NULL DEFAULT '',
                    type TEXT NOT NULL DEFAULT 'reminder',
                    content TEXT NOT NULL DEFAULT '',
                    cron TEXT NOT NULL DEFAULT '',
                    enabled INTEGER NOT NULL DEFAULT 1,
                    created_at INTEGER NOT NULL
                )"""
            )
            try { st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_qq_group_auto ON qq_group_automation(group_openid)") } catch (_: Exception) {}
            // QQ 全量运行日志（动态面板数据源）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS qq_logs (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    bot_appid TEXT NOT NULL DEFAULT '',
                    group_openid TEXT NOT NULL DEFAULT '',
                    user_openid TEXT NOT NULL DEFAULT '',
                    type TEXT NOT NULL DEFAULT 'message',
                    content TEXT NOT NULL DEFAULT '',
                    latency_ms INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL
                )"""
            )
            try { st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_qq_logs_time ON qq_logs(created_at DESC)") } catch (_: Exception) {}
            // ★ v1.166 系统动态持久化（首页 ⚡系统动态 历史记录数据源：模型切换/测速完成/故障转移/启动停止）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS gateway_logs (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    type TEXT NOT NULL DEFAULT 'info',
                    content TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL
                )"""
            )
            try { st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_gateway_logs_time ON gateway_logs(created_at DESC)") } catch (_: Exception) {}
            // ★ v1.195 多子 Agent 调度表（主 Agent 派生子任务后台并行跑，结果可查可回填）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS subagent_tasks (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    parent_user_id INTEGER NOT NULL DEFAULT 0,     -- 派发者（主 Agent 用户）
                    parent_channel TEXT NOT NULL DEFAULT 'chat',   -- 来源渠道 chat/qq/weixin/mp
                    parent_session TEXT NOT NULL DEFAULT '',       -- 来源会话标识（openid/会话id）
                    agent_name TEXT NOT NULL DEFAULT 'subagent',   -- 子 Agent 名称
                    task_desc TEXT NOT NULL DEFAULT '',            -- 子任务描述（给子 Agent 的指令）
                    model TEXT NOT NULL DEFAULT 'qtai-sj',         -- 子 Agent 用的模型
                    status TEXT NOT NULL DEFAULT 'running',        -- running/done/failed
                    result TEXT NOT NULL DEFAULT '',               -- 执行结果
                    error TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL,
                    finished_at INTEGER NOT NULL DEFAULT 0
                )"""
            )
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_subagent_parent ON subagent_tasks(parent_user_id, status)")
            // ★ v1.187 节点域名表：自定义接入域名（首页优先显示节点、隐藏IP；首次安装引导添加）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS node_domains (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    domain TEXT NOT NULL,
                    port INTEGER NOT NULL DEFAULT 80,
                    country TEXT NOT NULL DEFAULT '',
                    note TEXT NOT NULL DEFAULT '',
                    enabled INTEGER NOT NULL DEFAULT 1,
                    is_default INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL
                )"""
            )
            // QQ 用户积分（签到系统，按群独立：同一用户在不同群积分隔离）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS qq_points (
                    openid TEXT NOT NULL,
                    group_openid TEXT NOT NULL DEFAULT '',
                    points INTEGER NOT NULL DEFAULT 0,
                    sign_count INTEGER NOT NULL DEFAULT 0,
                    last_sign_date TEXT NOT NULL DEFAULT '',
                    updated_at INTEGER NOT NULL DEFAULT 0,
                    PRIMARY KEY (openid, group_openid)
                )"""
            )
            // 旧库迁移：补群字段（已存在则忽略）；旧表是 openid 单主键 → 若已建旧表则加列
            runCatching { st.executeUpdate("ALTER TABLE qq_points ADD COLUMN group_openid TEXT NOT NULL DEFAULT ''") }

            // ★ v76 计划任务表（AI 安排未来执行任务：提醒/稍后操作）
            st.execute(
                """CREATE TABLE IF NOT EXISTS scheduled_tasks (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    channel TEXT NOT NULL DEFAULT 'qq',          -- qq / weixin
                    user_openid TEXT NOT NULL DEFAULT '',
                    task_type TEXT NOT NULL DEFAULT 'remind',     -- remind / action / loop
                    content TEXT NOT NULL DEFAULT '',
                    run_at INTEGER NOT NULL DEFAULT 0,
                    status TEXT NOT NULL DEFAULT 'pending',       -- pending / done / cancelled
                    created_at INTEGER NOT NULL DEFAULT 0,
                    cron_expr TEXT NOT NULL DEFAULT ''            -- ★ v84 cron：5字段表达式，空=一次性
                )"""
            )
            // ★ v84 旧库迁移：补 cron_expr 列（cron 周期任务）
            runCatching { st.executeUpdate("ALTER TABLE scheduled_tasks ADD COLUMN cron_expr TEXT NOT NULL DEFAULT ''") }

            // ★ v85 旧库迁移：补 interval_minutes 列（固定间隔循环任务）
            runCatching { st.executeUpdate("ALTER TABLE scheduled_tasks ADD COLUMN interval_minutes INTEGER NOT NULL DEFAULT 0") }

            // ★ v85 更新历史表（前端/QQ/微信/qtai-sj 都可查；Git 对接在后续版本接入）
            st.execute(
                """CREATE TABLE IF NOT EXISTS update_logs (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    version TEXT NOT NULL DEFAULT '',
                    title TEXT NOT NULL DEFAULT '',
                    details TEXT NOT NULL DEFAULT '',
                    released_at INTEGER NOT NULL DEFAULT 0
                )"""
            )

            // ★ v88 待办任务表（对齐 todo_tool：QQ/微信/qtai-sj 都能建待办）
            st.execute(
                """CREATE TABLE IF NOT EXISTS todos (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    user_openid TEXT NOT NULL DEFAULT '',
                    channel TEXT NOT NULL DEFAULT 'qq',
                    content TEXT NOT NULL DEFAULT '',
                    done INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL DEFAULT 0,
                    done_at INTEGER NOT NULL DEFAULT 0
                )"""
            )
            // ★ v98 旧库迁移：补 remind_at 列（待办到点提醒，0=不提醒）
            runCatching { st.executeUpdate("ALTER TABLE todos ADD COLUMN remind_at INTEGER NOT NULL DEFAULT 0") }
            // 补 remind_sent 列（已推送标记，避免重复推）
            runCatching { st.executeUpdate("ALTER TABLE todos ADD COLUMN remind_sent INTEGER NOT NULL DEFAULT 0") }

            // ★ v92 响应缓存表（同请求短时间命中直接返回，省 token 省延迟；key=model+messages哈希）
            st.execute(
                """CREATE TABLE IF NOT EXISTS response_cache (
                    cache_key TEXT PRIMARY KEY,
                    response_body TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL DEFAULT 0
                )"""
            )

            // ★ v1.104 SSH 配置持久化表（重启不丢）
            st.execute(
                """CREATE TABLE IF NOT EXISTS ssh_configs (
                    name TEXT PRIMARY KEY,
                    host TEXT NOT NULL DEFAULT '',
                    port INTEGER NOT NULL DEFAULT 22,
                    username TEXT NOT NULL DEFAULT '',
                    password TEXT NOT NULL DEFAULT '',
                    private_key TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL DEFAULT 0
                )"""
            )
            // 旧库迁移：缓存表已存在则补列（无则忽略）
            runCatching { st.executeUpdate("ALTER TABLE response_cache ADD COLUMN hit_count INTEGER NOT NULL DEFAULT 0") }
            // ★ v1.232 P0-B Agent 运行状态持久化（重启不丢，实时沙盒面板数据源）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS agent_runs (
                    id TEXT PRIMARY KEY,
                    channel TEXT NOT NULL DEFAULT '',
                    user_key TEXT NOT NULL DEFAULT '',
                    user_name TEXT NOT NULL DEFAULT '',
                    status TEXT NOT NULL DEFAULT 'running',
                    round INTEGER NOT NULL DEFAULT 0,
                    current_action TEXT NOT NULL DEFAULT '',
                    tool_call TEXT NOT NULL DEFAULT '',
                    tool_result TEXT NOT NULL DEFAULT '',
                    started_at INTEGER NOT NULL DEFAULT 0,
                    updated_at INTEGER NOT NULL DEFAULT 0,
                    end_reason TEXT NOT NULL DEFAULT ''
                )"""
            )
            try { st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_agent_runs_status ON agent_runs(status)") } catch (_: Exception) {}
            // v1.286 老库补列：end_reason（区分正常 COMPLETED vs 真断链）
            runCatching { st.executeUpdate("ALTER TABLE agent_runs ADD COLUMN end_reason TEXT NOT NULL DEFAULT ''") }.onFailure { }

            // ★ v1.292 单模型订阅额度：货架包（管理员定义可购买的单模型额度包）
            //   例：「DeepSeek-V3 · p3服务商 · 额度100万token · 6元」
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS model_sub_packs (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    name TEXT NOT NULL DEFAULT '',
                    provider_id INTEGER NOT NULL DEFAULT 0,
                    model_id TEXT NOT NULL DEFAULT '',
                    quota_limit INTEGER NOT NULL DEFAULT 0,     -- 本包额度（token）
                    price REAL NOT NULL DEFAULT 0,              -- 售价（元）
                    days INTEGER NOT NULL DEFAULT 30,           -- 有效期（天），0=永久
                    intro TEXT NOT NULL DEFAULT '',
                    enabled INTEGER NOT NULL DEFAULT 1,
                    sort INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL
                )"""
            )
            try { st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_sub_packs_model ON model_sub_packs(model_id)") } catch (_: Exception) {}
            // ★ v1.292 单模型订阅额度：用户已购实例（按 provider+model 维度独立额度池，priority 高过套餐额度）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS model_subscriptions (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    user_id INTEGER NOT NULL DEFAULT 0,
                    pack_id INTEGER NOT NULL DEFAULT 0,
                    pack_name TEXT NOT NULL DEFAULT '',
                    provider_id INTEGER NOT NULL DEFAULT 0,
                    model_id TEXT NOT NULL DEFAULT '',
                    quota_limit INTEGER NOT NULL DEFAULT 0,     -- 总额度（token）
                    quota_used INTEGER NOT NULL DEFAULT 0,      -- 已用额度（token）
                    price REAL NOT NULL DEFAULT 0,
                    started_at INTEGER NOT NULL DEFAULT 0,
                    expire_at INTEGER NOT NULL DEFAULT 0,       -- 0=永久
                    enabled INTEGER NOT NULL DEFAULT 1
                )"""
            )
            try { st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_subs_user_model ON model_subscriptions(user_id, model_id)") } catch (_: Exception) {}

        }
    }

    private fun seedDefaults() {
        // 默认管理员账号 admin / admin888（首次启动自动创建）
        val count = queryOne("SELECT COUNT(*) FROM users WHERE username='admin'") ?: 0
        if (count == 0L) {
            val hash = org.mindrot.jbcrypt.BCrypt.hashpw("admin888", org.mindrot.jbcrypt.BCrypt.gensalt())
            stmt("INSERT INTO users (username, password_hash, role, display_name, created_at) VALUES ('admin', ?, 'admin', '管理员', ?)", hash, System.currentTimeMillis())
            println("✅ 已创建默认管理员账号：admin / admin888")
        }
    }

    // ============ 通用工具 ============

    private fun stmt(sql: String, vararg args: Any?) {
        conn.prepareStatement(sql).use { ps ->
            args.forEachIndexed { i, arg -> ps.setObject(i + 1, arg) }
            ps.executeUpdate()
        }
    }

    private fun query(sql: String, vararg args: Any?): List<Map<String, Any?>> {
        conn.prepareStatement(sql).use { ps ->
            args.forEachIndexed { i, arg -> ps.setObject(i + 1, arg) }
            ps.executeQuery().use { rs ->
                val cols = rs.metaData.columnCount
                val list = mutableListOf<Map<String, Any?>>()
                while (rs.next()) {
                    val row = mutableMapOf<String, Any?>()
                    for (c in 1..cols) row[rs.getMetaData().getColumnLabel(c)] = rs.getObject(c)
                    list.add(row)
                }
                return list
            }
        }
    }

    private fun queryOne(sql: String, vararg args: Any?): Long? {
        return query(sql, *args).firstOrNull()?.values?.firstOrNull()?.let {
            when (it) {
                is Number -> it.toLong()
                else -> it.toString().toLongOrNull()
            }
        }
    }

    private fun rowToProvider(r: Map<String, Any?>) = Provider(
        id = (r["id"] as Number).toLong(),
        name = r["name"] as? String ?: "",
        type = r["type"] as? String ?: "",
        baseUrl = r["base_url"] as? String ?: "",
        port = r["port"] as? String ?: "",
        apiKey = r["api_key"] as? String,
        isEnabled = (r["is_enabled"] as? Number)?.toInt() == 1,
        orderIndex = (r["order_index"] as? Number)?.toInt() ?: 0,
        chatPath = r["chat_path"] as? String,
        supportsSystemRole = (r["supports_system_role"] as? Number)?.toInt() == 1,
        customId = r["custom_id"] as? String ?: "",
        ownerId = (r["owner_id"] as? Number)?.toLong() ?: 0,
        isPublic = (r["is_public"] as? Number)?.toInt() == 1,
        contextLen = (r["context_len"] as? Number)?.toLong() ?: 0,
        maxContextLen = (r["max_context_len"] as? Number)?.toLong() ?: 0,
        genParams = r["gen_params"] as? String ?: "",
        rateLimitRpm = (r["rate_limit_rpm"] as? Number)?.toInt() ?: 0,
        maxConcurrency = (r["max_concurrency"] as? Number)?.toInt() ?: 0,
        keyPoolEnabled = (r["key_pool_enabled"] as? Number)?.toInt() == 1,
        keyPool = r["key_pool"] as? String ?: ""
    )

    private fun rowToModel(r: Map<String, Any?>) = AiModel(
        id = (r["id"] as Number).toLong(),
        providerId = (r["provider_id"] as Number).toLong(),
        modelId = r["model_id"] as? String ?: "",
        displayName = r["display_name"] as? String ?: "",
        isDefault = (r["is_default"] as? Number)?.toInt() == 1,
        syncStatus = r["sync_status"] as? String ?: "Pending",
        isEnabled = (r["is_enabled"] as? Number)?.toInt() == 1,
        customAlias = r["custom_alias"] as? String ?: "",
        useProxy = (r["use_proxy"] as? Number)?.toInt() == 1,
        contextWindow = (r["context_window"] as? Number)?.toInt() ?: 4096,
        ownerId = (r["owner_id"] as? Number)?.toLong() ?: 0,
        isPublic = (r["is_public"] as? Number)?.toInt() == 1,
        price = (r["price"] as? Number)?.toDouble() ?: 0.0,
        authorizedUsers = (r["authorized_users"] as? String ?: "[]").let { s ->
            try { kotlinx.serialization.json.Json.decodeFromString<List<Long>>(s) } catch (_: Exception) { emptyList() }
        },
        supportsVision = (r["supports_vision"] as? Number)?.toInt() == 1,
        supportsAudio = (r["supports_audio"] as? Number)?.toInt() == 1,
        supportsVideo = (r["supports_video"] as? Number)?.toInt() == 1,
        supportsTool = (r["supports_tool"] as? Number)?.toInt() == 1,
        weight = (r["weight"] as? Number)?.toInt() ?: 50
    )

    private fun rowToRoute(r: Map<String, Any?>) = RoutingRule(
        id = (r["id"] as Number).toLong(),
        name = r["name"] as? String ?: "",
        enabled = (r["enabled"] as? Number)?.toInt() == 1,
        priority = (r["priority"] as? Number)?.toInt() ?: 0,
        pathPattern = r["path_pattern"] as? String ?: "",
        modelPattern = r["model_pattern"] as? String ?: "",
        apiKeyPattern = r["api_key_pattern"] as? String ?: "",
        providerId = (r["provider_id"] as? Number)?.toLong(),
        targetModelKey = r["target_model_key"] as? String ?: "",
        action = r["action"] as? String ?: "route",
        blockMessage = r["block_message"] as? String ?: "",
        createdAt = (r["created_at"] as? Number)?.toLong() ?: 0,
        ownerId = (r["owner_id"] as? Number)?.toLong() ?: 0
    )

    // ============ 服务商 ============

    fun getProviders(): List<Provider> =
        query("SELECT * FROM providers ORDER BY order_index").map { rowToProvider(it) }

    fun getProviderById(id: Long): Provider? =
        query("SELECT * FROM providers WHERE id=?", id).firstOrNull()?.let { rowToProvider(it) }

    fun addProvider(p: Provider): Long {
        stmt(
            "INSERT INTO providers (name,type,base_url,port,api_key,is_enabled,order_index,chat_path,supports_system_role,custom_id,owner_id,is_public,context_len,max_context_len,gen_params,rate_limit_rpm,max_concurrency,key_pool_enabled,key_pool) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            p.name, p.type, p.baseUrl, p.port, p.apiKey, if (p.isEnabled) 1 else 0, p.orderIndex, p.chatPath, if (p.supportsSystemRole) 1 else 0, p.customId, p.ownerId, if (p.isPublic) 1 else 0,
            p.contextLen, p.maxContextLen, p.genParams, p.rateLimitRpm, p.maxConcurrency, if (p.keyPoolEnabled) 1 else 0, p.keyPool
        )
        return lastInsertId()
    }

    fun updateProvider(p: Provider) {
        stmt(
            "UPDATE providers SET name=?,type=?,base_url=?,port=?,api_key=?,is_enabled=?,order_index=?,chat_path=?,supports_system_role=?,custom_id=?,owner_id=?,is_public=?,context_len=?,max_context_len=?,gen_params=?,rate_limit_rpm=?,max_concurrency=?,key_pool_enabled=?,key_pool=? WHERE id=?",
            p.name, p.type, p.baseUrl, p.port, p.apiKey, if (p.isEnabled) 1 else 0, p.orderIndex, p.chatPath, if (p.supportsSystemRole) 1 else 0, p.customId, p.ownerId, if (p.isPublic) 1 else 0,
            p.contextLen, p.maxContextLen, p.genParams, p.rateLimitRpm, p.maxConcurrency, if (p.keyPoolEnabled) 1 else 0, p.keyPool, p.id
        )
    }

    fun deleteProvider(id: Long) {
        stmt("DELETE FROM providers WHERE id=?", id)
    }

    /** 仅获取某用户私有服务商 */
    fun getProvidersByOwner(ownerId: Long): List<Provider> =
        query("SELECT * FROM providers WHERE owner_id=? ORDER BY order_index", ownerId).map { rowToProvider(it) }

    /** 系统资源 + 某用户私有资源 + ★ v1.318.22 别人设为「公用」的资源（原来漏了 is_public=1，导致别人的公用项一条都查不出来） */
    fun getVisibleProviders(ownerId: Long): List<Provider> =
        query("SELECT * FROM providers WHERE owner_id=0 OR owner_id=? OR is_public=1 ORDER BY order_index", ownerId).map { rowToProvider(it) }

    private fun lastInsertId(): Long {
        return queryOne("SELECT last_insert_rowid()") ?: 0
    }

    // ============ 模型 ============

    fun getModels(): List<AiModel> =
        query("SELECT * FROM models ORDER BY id").map { rowToModel(it) }

    fun getEnabledModels(): List<AiModel> =
        query("SELECT * FROM models WHERE is_enabled=1 ORDER BY id").map { rowToModel(it) }

    fun getModelById(id: Long): AiModel? =
        query("SELECT * FROM models WHERE id=?", id).firstOrNull()?.let { rowToModel(it) }

    fun getModelByKey(providerId: Long, modelId: String): AiModel? =
        query("SELECT * FROM models WHERE provider_id=? AND model_id=?", providerId, modelId).firstOrNull()?.let { rowToModel(it) }

    /** ★ v1.172 按别名反查真实模型：customAlias 精确命中（别名=模型的自定义显示名，对外使用时直接映射回真实模型） */
    fun findModelByAlias(alias: String): AiModel? {
        if (alias.isBlank()) return null
        return query("SELECT * FROM models WHERE custom_alias=? AND custom_alias<>'' LIMIT 1", alias).firstOrNull()?.let { rowToModel(it) }
    }

    /** 系统资源 + 某用户私有资源 + ★ v1.318.22 别人设为「公用」的模型 + 被单独授权给自己的模型
     *  （根因：原 SQL 只有 owner_id=0 OR owner_id=?，把别人的公用模型与「授权给我」的模型全挡住了）。
     *  LIKE 只是粗筛，返回前逐条精确校验 ownerId/isPublic/authorizedUsers，避免 19 误命中 190。 */
    fun getVisibleModels(ownerId: Long): List<AiModel> =
        query(
            "SELECT * FROM models WHERE owner_id=0 OR owner_id=? OR is_public=1 OR authorized_users LIKE ? ORDER BY id",
            ownerId, "%" + ownerId + "%"
        ).map { rowToModel(it) }
            .filter { it.ownerId == 0L || it.ownerId == ownerId || it.isPublic || it.authorizedUsers.contains(ownerId) }

    fun addModel(m: AiModel): Long {
        val authorized = kotlinx.serialization.json.Json.encodeToString(m.authorizedUsers)
        stmt(
            "INSERT INTO models (provider_id,model_id,display_name,is_default,sync_status,is_enabled,custom_alias,use_proxy,context_window,owner_id,is_public,price,authorized_users,supports_vision,supports_audio,supports_video,supports_tool,weight,channel_group) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            m.providerId, m.modelId, m.displayName, if (m.isDefault) 1 else 0, m.syncStatus, if (m.isEnabled) 1 else 0, m.customAlias, if (m.useProxy) 1 else 0, m.contextWindow, m.ownerId, if (m.isPublic) 1 else 0, m.price, authorized, if (m.supportsVision) 1 else 0, if (m.supportsAudio) 1 else 0, if (m.supportsVideo) 1 else 0, if (m.supportsTool) 1 else 0, m.weight, m.channelGroup
        )
        return lastInsertId()
    }
    fun updateModel(m: AiModel) {
        val authorized = kotlinx.serialization.json.Json.encodeToString(m.authorizedUsers)
        stmt(
            "UPDATE models SET provider_id=?,model_id=?,display_name=?,is_default=?,sync_status=?,is_enabled=?,custom_alias=?,use_proxy=?,context_window=?,owner_id=?,is_public=?,price=?,authorized_users=?,supports_vision=?,supports_audio=?,supports_video=?,supports_tool=?,weight=?,channel_group=? WHERE id=?",
            m.providerId, m.modelId, m.displayName, if (m.isDefault) 1 else 0, m.syncStatus, if (m.isEnabled) 1 else 0, m.customAlias, if (m.useProxy) 1 else 0, m.contextWindow, m.ownerId, if (m.isPublic) 1 else 0, m.price, authorized, if (m.supportsVision) 1 else 0, if (m.supportsAudio) 1 else 0, if (m.supportsVideo) 1 else 0, if (m.supportsTool) 1 else 0, m.weight, m.channelGroup, m.id
        )
    }

    fun deleteModel(id: Long) {
        stmt("DELETE FROM models WHERE id=?", id)
    }
    fun deleteModelsByProvider(providerId: Long) {
        stmt("DELETE FROM models WHERE provider_id=?", providerId)
    }

    // ============ 模型隐藏（★ v1.173 按用户隔离，非全局） ============

    /** 表：记录 "哪个用户隐藏了哪个模型"（user_id + model_id 唯一） */
    // ★ v1.245 知识库向量表（语义检索缓存；chunk_index + model 唯一）
    fun ensureKbVecTable() {
        runCatching { stmt("CREATE TABLE IF NOT EXISTS kb_vec (kb_id INTEGER NOT NULL, chunk_id INTEGER NOT NULL, model TEXT NOT NULL, dim INTEGER NOT NULL, vec TEXT NOT NULL, created_at INTEGER NOT NULL, PRIMARY KEY(kb_id, chunk_id, model))") }
    }

    fun createModelHiddenTable() {
        ensureKbVecTable()
        runCatching { stmt("CREATE TABLE IF NOT EXISTS kb_vec (kb_id INTEGER NOT NULL, chunk_id INTEGER NOT NULL, model TEXT NOT NULL, dim INTEGER NOT NULL, vec TEXT NOT NULL, created_at INTEGER NOT NULL, PRIMARY KEY(kb_id, chunk_id, model))") }
        runCatching { stmt("CREATE TABLE IF NOT EXISTS model_hidden (user_id INTEGER NOT NULL, model_id INTEGER NOT NULL, created_at INTEGER NOT NULL, PRIMARY KEY (user_id, model_id))") }
    }

    /** 用户隐藏的模型ID集合 */
    fun getHiddenModelIds(userId: Long): Set<Long> = runCatching {
        query("SELECT model_id FROM model_hidden WHERE user_id=?", userId)
            .mapNotNull { (it["model_id"] as? Number)?.toLong() }
            .toSet()
    }.getOrDefault(emptySet())

    /** 隐藏模型（幂等） */
    fun hideModel(userId: Long, modelId: Long) {
        createModelHiddenTable()
        stmt("INSERT OR IGNORE INTO model_hidden (user_id, model_id, created_at) VALUES (?,?,?)", userId, modelId, System.currentTimeMillis())
    }

    /** 取消隐藏（幂等） */
    fun unhideModel(userId: Long, modelId: Long) {
        createModelHiddenTable()
        stmt("DELETE FROM model_hidden WHERE user_id=? AND model_id=?", userId, modelId)
    }

    // ============ 会话 ============
    fun getConversations(): List<Conversation> =
        query("SELECT * FROM conversations ORDER BY updated_at DESC").map {
            Conversation(
                id = (it["id"] as Number).toLong(),
                title = it["title"] as? String ?: "新对话",
                createdAt = (it["created_at"] as? Number)?.toLong() ?: 0,
                updatedAt = (it["updated_at"] as? Number)?.toLong() ?: 0,
                userId = (it["user_id"] as? Number)?.toLong()
            )
        }

    /** 按用户获取会话（多租户：用户只看自己的） */
    fun getConversationsByUser(userId: Long): List<Conversation> =
        query("SELECT * FROM conversations WHERE user_id=? OR user_id IS NULL ORDER BY updated_at DESC", userId).map {
            Conversation(
                id = (it["id"] as Number).toLong(),
                title = it["title"] as? String ?: "新对话",
                createdAt = (it["created_at"] as? Number)?.toLong() ?: 0,
                updatedAt = (it["updated_at"] as? Number)?.toLong() ?: 0,
                userId = (it["user_id"] as? Number)?.toLong()
            )
        }

    fun getConversationById(id: Long): Conversation? =
        query("SELECT * FROM conversations WHERE id=?", id).firstOrNull()?.let {
            Conversation(
                id = (it["id"] as Number).toLong(),
                title = it["title"] as? String ?: "新对话",
                createdAt = (it["created_at"] as? Number)?.toLong() ?: 0,
                updatedAt = (it["updated_at"] as? Number)?.toLong() ?: 0,
                userId = (it["user_id"] as? Number)?.toLong()
            )
        }

    fun addConversation(title: String, userId: Long? = null): Long {
        val now = System.currentTimeMillis()
        stmt("INSERT INTO conversations (title, created_at, updated_at, user_id) VALUES (?,?,?,?)", title, now, now, userId)
        return lastInsertId()
    }

    fun updateConversationTitle(id: Long, title: String) {
        stmt("UPDATE conversations SET title=?, updated_at=? WHERE id=?", title, System.currentTimeMillis(), id)
    }

    fun deleteConversation(id: Long) {
        stmt("DELETE FROM conversations WHERE id=?", id)
    }

    // ============ 消息 ============

    fun getMessagesByConversation(convId: Long): List<ChatMessage> =
        query("SELECT * FROM chat_messages WHERE conversation_id=? ORDER BY id", convId).map {
            ChatMessage(
                id = (it["id"] as Number).toLong(),
                conversationId = (it["conversation_id"] as Number).toLong(),
                role = it["role"] as? String ?: "user",
                content = it["content"] as? String ?: "",
                modelId = it["model_id"] as? String ?: "",
                createdAt = (it["created_at"] as? Number)?.toLong() ?: 0,
                parentId = (it["parent_id"] as? Number)?.toLong() ?: 0
            )
        }

    /** ★ v1.311 单条消息查询（归属校验用；原先只有按会话列表，缺单条） */
    fun getMessageById(msgId: Long): ChatMessage? =
        query("SELECT * FROM chat_messages WHERE id=?", msgId).firstOrNull()?.let {
            ChatMessage(
                id = (it["id"] as Number).toLong(),
                conversationId = (it["conversation_id"] as Number).toLong(),
                role = it["role"] as? String ?: "user",
                content = it["content"] as? String ?: "",
                modelId = it["model_id"] as? String ?: "",
                createdAt = (it["created_at"] as? Number)?.toLong() ?: 0,
                parentId = (it["parent_id"] as? Number)?.toLong() ?: 0
            )
        }

    /** ★ v1.311 覆盖余额：管理员专用。必须写 balance_log(type='admin_set')，不允许无声改数 */
    fun setBalance(userId: Long, newBalance: Double, adminId: Long, adminName: String, reason: String): Boolean {
        if (newBalance < 0) return false
        if (reason.isBlank()) return false
        val before = getUserBalance(userId)
        if (before == newBalance) return true
        return runCatching {
            synchronized(this) {
                conn.autoCommit = false
                try {
                    stmt("UPDATE users SET balance=? WHERE id=?", newBalance, userId)
                    val bal = getUserBalance(userId)
                    addBalanceLog(userId, "admin_set", newBalance - before, "[$adminName] 覆盖余额 ${"%.2f".format(before)} → ${"%.2f".format(newBalance)}：$reason")
                    conn.commit()
                    true
                } catch (e: Exception) {
                    runCatching { conn.rollback() }
                    throw e
                } finally {
                    runCatching { conn.autoCommit = true }
                }
            }
        }.getOrElse { false }
    }

    /** ★ v1.311 加/减余额（含理由），余额不足返回 false 不做成负数 */
    fun adjustBalance(userId: Long, delta: Double, allowNegative: Boolean,
                      adminId: Long, adminName: String, reason: String): BalanceAdjustResult {
        if (delta == 0.0) return BalanceAdjustResult(false, 0.0, "变动额不能为 0")
        val before = getUserBalance(userId)
        val after = before + delta
        if (after < 0 && !allowNegative) return BalanceAdjustResult(false, before, "余额不足：当前 ${"%.2f".format(before)}")
        return runCatching {
            synchronized(this) {
                conn.autoCommit = false
                try {
                    stmt("UPDATE users SET balance=? WHERE id=?", after, userId)
                    val bal = getUserBalance(userId)
                    addBalanceLog(userId, if (delta > 0) "admin_add" else "admin_sub", delta,
                        "[$adminName] ${if (delta > 0) "+" else ""}${"%.2f".format(delta)}：$reason")
                    conn.commit()
                    BalanceAdjustResult(true, bal, "")
                } catch (e: Exception) {
                    runCatching { conn.rollback() }
                    throw e
                } finally {
                    runCatching { conn.autoCommit = true }
                }
            }
        }.getOrElse { BalanceAdjustResult(false, before, "操作异常：${it.message}") }
    }

    data class BalanceAdjustResult(val ok: Boolean, val balanceAfter: Double, val reason: String)

    /** ★ v1.311 改名：2~20 字、查重、留痕 */
    fun renameUser(userId: Long, newName: String): RenameResult {
        val name = newName.trim()
        if (name.length < 2 || name.length > 20) return RenameResult(false, "用户名需 2~20 字")
        val taken = queryOne("SELECT COUNT(*) FROM users WHERE username=? AND id<>?", name, userId) ?: 0L
        if (taken > 0) return RenameResult(false, "用户名已存在")
        return runCatching {
            synchronized(this) {
                conn.autoCommit = false
                try {
                    stmt("UPDATE users SET username=? WHERE id=?", name, userId)
                    conn.commit()
                    RenameResult(true, "")
                } catch (e: Exception) {
                    runCatching { conn.rollback() }
                    throw e
                } finally {
                    runCatching { conn.autoCommit = true }
                }
            }
        }.getOrElse { RenameResult(false, "操作异常：${it.message}") }
    }

    data class RenameResult(val ok: Boolean, val reason: String)

    /** ★ v1.311 覆盖某订阅实例的剩余额度（额度包「还剩多少」可手调） */
    fun setSubQuotaRemaining(subId: Long, newRemaining: Long, adminId: Long, reason: String): Boolean {
        if (newRemaining < 0) return false
        return runCatching {
            synchronized(this) {
                conn.autoCommit = false
                try {
                    val row = query("SELECT user_id, quota_limit, quota_used FROM model_subscriptions WHERE id=?", subId)
                        .firstOrNull() ?: return@synchronized false
                    val limit = (row["quota_limit"] as? Number)?.toLong() ?: 0L
                    if (newRemaining > limit) return@synchronized false
                    val used = limit - newRemaining
                    // stmt() 返回 Unit，用回读校验是否真的写进去了
                    stmt("UPDATE model_subscriptions SET quota_used=? WHERE id=?",
                        used, subId)
                    val verify = query("SELECT quota_used FROM model_subscriptions WHERE id=?", subId)
                        .firstOrNull()?.get("quota_used")?.let { (it as? Number)?.toLong() }
                    val ok = verify == used
                    if (ok) {
                        addOpLog(adminId, "admin", "调整额度包剩余",
                            "订阅#$subId 剩余 → $newRemaining：$reason", "")
                    }
                    conn.commit()
                    ok
                } catch (e: Exception) {
                    runCatching { conn.rollback() }
                    throw e
                } finally {
                    runCatching { conn.autoCommit = true }
                }
            }
        }.getOrElse { false }
    }

    /** ★ v1.311 额度包水位（管理员总览用） */
    fun subPackWatermark(): List<Map<String, Any?>> = query(
        """SELECT p.id AS packId, p.name, p.quota_limit AS quota,
                  COALESCE(SUM(s.quota_limit - s.quota_used),0) AS sold,
                  COUNT(s.id) AS cnt
           FROM model_sub_packs p
           LEFT JOIN model_subscriptions s ON s.pack_id=p.id AND s.enabled=1
           GROUP BY p.id ORDER BY p.sort"""
    )

    /** ★ v1.311 当前用户订阅实例（含剩余/总量） */
    fun userSubscriptions(userId: Long): List<Map<String, Any?>> = query(
        """SELECT id, pack_id, pack_name, provider_id, model_id, quota_limit, quota_used,
                  price, started_at, expire_at, enabled,
                  (quota_limit - quota_used) AS remaining,
                  CASE WHEN quota_limit > 0
                       THEN CAST((quota_limit - quota_used) AS REAL) / quota_limit
                       ELSE 0 END AS pct
           FROM model_subscriptions WHERE user_id=? ORDER BY id DESC""", userId
    )

    fun addMessage(msg: ChatMessage): Long {
        stmt(
            "INSERT INTO chat_messages (conversation_id, role, content, model_id, created_at, parent_id) VALUES (?,?,?,?,?,?)",
            msg.conversationId, msg.role, msg.content, msg.modelId, msg.createdAt, msg.parentId
        )
        return lastInsertId()
    }

    /** ★ v86 更新消息内容（编辑历史消息用） */
    fun updateChatMessageContent(id: Long, content: String) {
        stmt("UPDATE chat_messages SET content=? WHERE id=?", content, id)
    }

    // ============ 树形对话分支（v86：重生成/编辑历史消息生成分叉） ============

    /** ★ v86 从指定消息截断：删除该消息之后的所有消息（重生成时用） */
    fun truncateMessagesAfter(convId: Long, afterId: Long) {
        stmt("DELETE FROM chat_messages WHERE conversation_id=? AND id>?", convId, afterId)
    }

    /** ★ v86 获取消息链（沿 parent_id 追溯到根的主线消息，用于重生成上下文） */
    fun getMessageChain(messages: List<ChatMessage>, startId: Long): List<ChatMessage> {
        val byId = messages.associateBy { it.id }
        val chain = mutableListOf<ChatMessage>()
        var cur = byId[startId]
        while (cur != null) {
            chain.add(0, cur)
            cur = if (cur.parentId > 0) byId[cur.parentId] else null
        }
        return chain
    }

    // ============ Token 预算上下文压缩（v86：Context Compact） ============

    /** ★ v86 上下文压缩：保留最近 N 条原文，更早的折叠成一段摘要（摘要置于消息流头部，不丢脉络） */
    fun compactContext(convId: Long, keepLast: Int): Boolean {
        val msgs = getMessagesByConversation(convId)
        if (msgs.size <= keepLast + 2) return false  // 不够长不压
        val old = msgs.dropLast(keepLast)
        val recent = msgs.takeLast(keepLast)
        if (old.isEmpty() || recent.isEmpty()) return false
        // 旧消息拼摘要（截断保护：最多 1500 字）
        val oldContent = old.joinToString("\n") { m ->
            "${if (m.role == "user") "用户" else if (m.role == "assistant") "助手" else "系统"}: ${m.content.take(200)}"
        }.take(1500)
        val summary = "【上下文已压缩】以下是更早的对话摘要（继续当前对话，历史细节已折叠）：\n$oldContent"
        // 第一条旧消息改成摘要（id 最小→自然排在头部），其余旧消息删除
        stmt("UPDATE chat_messages SET role='system', content=?, model_id='' WHERE id=?", summary, old.first().id)
        old.drop(1).forEach { m -> stmt("DELETE FROM chat_messages WHERE id=?", m.id) }
        return true
    }

    // ============ 用量统计 ============

    fun addTokenUsage(t: TokenUsage) {
        stmt(
            "INSERT INTO token_usage (model_key,model_name,provider_id,prompt_tokens,completion_tokens,total_tokens,upload_bytes,download_bytes,api_key_label,user_id,cost,created_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
            t.modelKey, t.modelName, t.providerId, t.promptTokens, t.completionTokens, t.totalTokens, t.uploadBytes, t.downloadBytes, t.apiKeyLabel, t.userId, t.cost, t.createdAt
        )
    }

    fun getTokenUsageSummary(): List<Map<String, Any?>> =
        query("SELECT model_key, model_name, provider_id, SUM(prompt_tokens) as prompt_tokens, SUM(completion_tokens) as completion_tokens, SUM(total_tokens) as total_tokens, SUM(upload_bytes) as upload_bytes, SUM(download_bytes) as download_bytes, SUM(cost) as cost, COUNT(*) as calls FROM token_usage GROUP BY model_key ORDER BY total_tokens DESC")

    /** 按用户维度的用量汇总（商业化）★v1.115 补全 upload/download（之前漏了导致普通用户统计缺列） */
    fun getTokenUsageByUser(userId: Long): List<Map<String, Any?>> =
        query("SELECT model_key, model_name, provider_id, SUM(prompt_tokens) as prompt_tokens, SUM(completion_tokens) as completion_tokens, SUM(total_tokens) as total_tokens, SUM(upload_bytes) as upload_bytes, SUM(download_bytes) as download_bytes, SUM(cost) as cost, COUNT(*) as calls FROM token_usage WHERE user_id=? GROUP BY model_key ORDER BY total_tokens DESC", userId)

    fun getTokenUsageRecent(limit: Int = 200): List<TokenUsage> =
        query("SELECT * FROM token_usage ORDER BY id DESC LIMIT $limit").map {
            TokenUsage(
                id = (it["id"] as Number).toLong(),
                modelKey = it["model_key"] as? String ?: "",
                modelName = it["model_name"] as? String ?: "",
                providerId = (it["provider_id"] as? Number)?.toLong() ?: 0,
                promptTokens = (it["prompt_tokens"] as? Number)?.toLong() ?: 0,
                completionTokens = (it["completion_tokens"] as? Number)?.toLong() ?: 0,
                totalTokens = (it["total_tokens"] as? Number)?.toLong() ?: 0,
                uploadBytes = (it["upload_bytes"] as? Number)?.toLong() ?: 0,
                downloadBytes = (it["download_bytes"] as? Number)?.toLong() ?: 0,
                apiKeyLabel = it["api_key_label"] as? String ?: "",
                userId = (it["user_id"] as? Number)?.toLong() ?: 0,
                cost = (it["cost"] as? Number)?.toDouble() ?: 0.0,
                createdAt = (it["created_at"] as? Number)?.toLong() ?: 0
            )
        }

    /** 当前用户自己的传输明细（普通用户用量隔离） */
    fun getTokenUsageRecentByUser(userId: Long, limit: Int = 200): List<TokenUsage> =
        query("SELECT * FROM token_usage WHERE user_id=? ORDER BY id DESC LIMIT $limit", userId).map {
            TokenUsage(
                id = (it["id"] as Number).toLong(),
                modelKey = it["model_key"] as? String ?: "",
                modelName = it["model_name"] as? String ?: "",
                providerId = (it["provider_id"] as? Number)?.toLong() ?: 0,
                promptTokens = (it["prompt_tokens"] as? Number)?.toLong() ?: 0,
                completionTokens = (it["completion_tokens"] as? Number)?.toLong() ?: 0,
                totalTokens = (it["total_tokens"] as? Number)?.toLong() ?: 0,
                uploadBytes = (it["upload_bytes"] as? Number)?.toLong() ?: 0,
                downloadBytes = (it["download_bytes"] as? Number)?.toLong() ?: 0,
                apiKeyLabel = it["api_key_label"] as? String ?: "",
                userId = (it["user_id"] as? Number)?.toLong() ?: 0,
                cost = (it["cost"] as? Number)?.toDouble() ?: 0.0,
                createdAt = (it["created_at"] as? Number)?.toLong() ?: 0
            )
        }

    /** 按 API Key 分组的用量（对齐原APP StatsScreen apiKeyUsageRows） */
    fun getTokenUsageByApiKey(): List<Map<String, Any?>> =
        query("SELECT api_key_label, COUNT(*) as calls, SUM(prompt_tokens) as prompt_tokens, SUM(completion_tokens) as completion_tokens, SUM(total_tokens) as total_tokens, SUM(upload_bytes) as upload_bytes, SUM(download_bytes) as download_bytes, SUM(cost) as cost FROM token_usage WHERE api_key_label != '' GROUP BY api_key_label ORDER BY total_tokens DESC")

    /** 当前用户按 API Key 分组的用量（用户隔离） */
    fun getTokenUsageByApiKeyForUser(userId: Long): List<Map<String, Any?>> =
        query("SELECT api_key_label, COUNT(*) as calls, SUM(prompt_tokens) as prompt_tokens, SUM(completion_tokens) as completion_tokens, SUM(total_tokens) as total_tokens, SUM(upload_bytes) as upload_bytes, SUM(download_bytes) as download_bytes, SUM(cost) as cost FROM token_usage WHERE api_key_label != '' AND user_id=? GROUP BY api_key_label ORDER BY total_tokens DESC", userId)

    fun clearTokenUsage() {
        stmt("DELETE FROM token_usage")
    }

    /** 当前用户清空自己的用量（用户独立清理） */
    fun clearTokenUsageByUser(userId: Long) {
        stmt("DELETE FROM token_usage WHERE user_id=?", userId)
    }

    /** 删除单条用量记录（校验属主：管理员可删任何，普通用户只能删自己的） */
    fun deleteTokenUsage(id: Long, userId: Long? = null): Boolean {
        val sql = if (userId != null && userId > 0) "DELETE FROM token_usage WHERE id=? AND user_id=?" else "DELETE FROM token_usage WHERE id=?"
        return try {
            conn.prepareStatement(sql).use { ps ->
                ps.setObject(1, id)
                if (userId != null && userId > 0) ps.setObject(2, userId)
                ps.executeUpdate() > 0
            }
        } catch (_: Exception) { false }
    }

    /** 按模型删除用量（当前用户可见范围；管理员可删任意模型） */
    fun deleteTokenUsageByModel(modelKey: String, userId: Long? = null): Int {
        val sql = if (userId != null && userId > 0) "DELETE FROM token_usage WHERE model_key=? AND user_id=?" else "DELETE FROM token_usage WHERE model_key=?"
        return try {
            conn.prepareStatement(sql).use { ps ->
                ps.setObject(1, modelKey)
                if (userId != null && userId > 0) ps.setObject(2, userId)
                ps.executeUpdate()
            }
        } catch (_: Exception) { 0 }
    }

    /** ★ v1.107 按 API Key label 删除用量（管理员可删任意；普通用户删自己的） */
    fun deleteTokenUsageByApiKey(label: String, userId: Long? = null): Int {
        val sql = if (userId != null && userId > 0) "DELETE FROM token_usage WHERE api_key_label=? AND user_id=?" else "DELETE FROM token_usage WHERE api_key_label=?"
        return try {
            conn.prepareStatement(sql).use { ps ->
                ps.setObject(1, label)
                if (userId != null && userId > 0) ps.setObject(2, userId)
                ps.executeUpdate()
            }
        } catch (_: Exception) { 0 }
    }

    // ============ 测速历史 ============

    fun addSpeedHistory(s: SpeedHistory) {
        stmt(
            "INSERT INTO speed_history (model_key,model_name,provider_id,ttft_ms,tps,total_ms,success,measured_at,channel_mask) VALUES (?,?,?,?,?,?,?,?,?)",
            s.modelKey, s.modelName, s.providerId, s.ttftMs, s.tps, s.totalMs, if (s.success) 1 else 0, s.measuredAt, s.channelMask
        )
    }

    /** ★ v1.275 每模型最近一条测速记录（启动预热 healthCache 用，零网络开销） */
    fun getLatestSpeedHistoryPerModel(): List<SpeedHistory> =
        query("SELECT * FROM speed_history WHERE id IN (SELECT MAX(id) FROM speed_history GROUP BY model_key)").map {
            SpeedHistory(
                id = (it["id"] as Number).toLong(),
                modelKey = it["model_key"] as? String ?: "",
                modelName = it["model_name"] as? String ?: "",
                providerId = (it["provider_id"] as? Number)?.toLong() ?: 0,
                ttftMs = (it["ttft_ms"] as? Number)?.toInt() ?: 0,
                tps = (it["tps"] as? Number)?.toDouble() ?: 0.0,
                totalMs = (it["total_ms"] as? Number)?.toInt() ?: 0,
                success = (it["success"] as? Number)?.toInt() == 1,
                measuredAt = (it["measured_at"] as? Number)?.toLong() ?: 0,
                channelMask = (it["channel_mask"] as? Number)?.toInt() ?: 0
            )
        }

    fun getSpeedHistoryByModel(modelKey: String, limit: Int = 50): List<SpeedHistory> =
        query("SELECT * FROM speed_history WHERE model_key=? ORDER BY id DESC LIMIT $limit", modelKey).map {
            SpeedHistory(
                id = (it["id"] as Number).toLong(),
                modelKey = it["model_key"] as? String ?: "",
                modelName = it["model_name"] as? String ?: "",
                providerId = (it["provider_id"] as? Number)?.toLong() ?: 0,
                ttftMs = (it["ttft_ms"] as? Number)?.toInt() ?: 0,
                tps = (it["tps"] as? Number)?.toDouble() ?: 0.0,
                totalMs = (it["total_ms"] as? Number)?.toInt() ?: 0,
                success = (it["success"] as? Number)?.toInt() == 1,
                measuredAt = (it["measured_at"] as? Number)?.toLong() ?: 0,
                channelMask = (it["channel_mask"] as? Number)?.toInt() ?: 0
            )
        }

    // ============ 路由规则 ============

    fun getRoutingRules(): List<RoutingRule> =
        query("SELECT * FROM routing_rule ORDER BY priority DESC").map { rowToRoute(it) }

    fun getVisibleRoutingRules(ownerId: Long): List<RoutingRule> =
        query("SELECT * FROM routing_rule WHERE owner_id=0 OR owner_id=? ORDER BY priority DESC", ownerId).map { rowToRoute(it) }

    fun addRoutingRule(r: RoutingRule): Long {
        stmt(
            "INSERT INTO routing_rule (name,enabled,priority,path_pattern,model_pattern,api_key_pattern,provider_id,target_model_key,action,block_message,created_at,owner_id) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
            r.name, if (r.enabled) 1 else 0, r.priority, r.pathPattern, r.modelPattern, r.apiKeyPattern, r.providerId, r.targetModelKey, r.action, r.blockMessage, r.createdAt, r.ownerId
        )
        return lastInsertId()
    }

    fun deleteRoutingRule(id: Long) {
        stmt("DELETE FROM routing_rule WHERE id=?", id)
    }

    // ============ 用户 ============

    fun getUserByUsername(username: String): User? =
        query("SELECT * FROM users WHERE username=?", username).firstOrNull()?.let { rowToUser(it) }

    fun getUserById(id: Long): User? =
        query("SELECT * FROM users WHERE id=?", id).firstOrNull()?.let { rowToUser(it) }

    fun getUserByInviteCode(code: String): User? =
        query("SELECT * FROM users WHERE invite_code=? LIMIT 1", code).firstOrNull()?.let { rowToUser(it) }

    /** 邀请人数（分销） */
    fun getInvitedCount(inviterId: Long): Long =
        queryOne("SELECT COUNT(*) FROM users WHERE inviter_id=?", inviterId) ?: 0

    fun getUsers(): List<User> =
        query("SELECT * FROM users ORDER BY id").map { rowToUser(it) }

    /** 代理的下级用户（自己开的号/邀请的号，按 inviter_id 归属） */
    fun getUsersByInviter(inviterId: Long): List<User> =
        query("SELECT * FROM users WHERE inviter_id=? ORDER BY id", inviterId).map { rowToUser(it) }

    /** 判断某用户是否是当前用户的下级（代理管理校验） */
    fun isSubordinate(parentId: Long, childId: Long): Boolean =
        queryOne("SELECT COUNT(*) FROM users WHERE id=? AND inviter_id=?", childId, parentId)?.let { it > 0 } ?: false

    /** 行转User（含额度/绑定模型/权限/余额） */
    private fun rowToUser(it: Map<String, Any?>): User = User(
        id = (it["id"] as Number).toLong(),
        username = it["username"] as? String ?: "",
        passwordHash = it["password_hash"] as? String ?: "",
        role = it["role"] as? String ?: "user",
        displayName = it["display_name"] as? String ?: "",
        createdAt = (it["created_at"] as? Number)?.toLong() ?: 0,
        lastLoginAt = (it["last_login_at"] as? Number)?.toLong() ?: 0,
        quotaLimit = (it["quota_limit"] as? Number)?.toLong() ?: 0,
        quotaUsed = (it["quota_used"] as? Number)?.toLong() ?: 0,
        bindModels = try {
            kotlinx.serialization.json.Json.decodeFromString<List<String>>(it["bind_models"] as? String ?: "[]")
        } catch (_: Exception) { emptyList() },
        permissions = try {
            kotlinx.serialization.json.Json.decodeFromString<List<String>>(it["permissions"] as? String ?: "[]")
        } catch (_: Exception) { emptyList() },
        balance = (it["balance"] as? Number)?.toDouble() ?: 0.0,
        totalRecharge = (it["total_recharge"] as? Number)?.toDouble() ?: 0.0,
        inviterId = (it["inviter_id"] as? Number)?.toLong() ?: 0,
        inviteCode = it["invite_code"] as? String ?: "",
        commissionRate = (it["commission_rate"] as? Number)?.toDouble() ?: 0.1,
        email = it["email"] as? String ?: "",
        notifyEnabled = (it["notify_enabled"] as? Number)?.toInt() == 1,
        plan = it["plan"] as? String ?: "free",
        planExpireAt = (it["plan_expire_at"] as? Number)?.toLong() ?: 0,
        totpSecret = it["totp_secret"] as? String ?: ""
    )

    /** 更新用户绑定邮箱 + 通知开关（个人中心） */
    fun updateUserEmail(userId: Long, email: String, notifyEnabled: Boolean) {
        stmt("UPDATE users SET email=?, notify_enabled=? WHERE id=?", email, if (notifyEnabled) 1 else 0, userId)
    }

    /** ★ v1.166 两步验证：设置/清除 TOTP 密钥 */
    fun setTotpSecret(userId: Long, secret: String) {
        stmt("UPDATE users SET totp_secret=? WHERE id=?", secret, userId)
    }
    fun getTotpSecret(userId: Long): String = getUserById(userId)?.totpSecret ?: ""

    fun updateUserDisplayName(userId: Long, displayName: String) {
        stmt("UPDATE users SET display_name=? WHERE id=?", displayName, userId)
    }

    /** 生成唯一邀请码（用户ID+随机，避免老用户空码/临时码不持久化问题） */
    private fun generateUniqueInviteCode(): String {
        while (true) {
            val rand = (1000 + kotlin.random.Random.nextInt(9000)).toString()
            val code = "QT" + rand + (System.currentTimeMillis() % 100000L).toString().padStart(5, '0')
            if (getUserByInviteCode(code) == null) return code
        }
    }

    /** 确保用户有持久化邀请码：空码时生成并写回（老用户迁移 + 分销中心/个人中心统一） */
    fun ensureInviteCode(userId: Long): String {
        val user = getUserById(userId) ?: return ""
        if (user.inviteCode.isNotBlank()) return user.inviteCode
        val code = generateUniqueInviteCode()
        stmt("UPDATE users SET invite_code=? WHERE id=?", code, userId)
        return code
    }

    /** ★ v1.192 累计佣金收益（balance_log 中 type=commission 的正向总和，充值/消费返佣+模型分成合计） */
    fun getTotalCommission(userId: Long): Double =
        query("SELECT COALESCE(SUM(amount),0) AS s FROM balance_log WHERE user_id=? AND type='commission' AND amount>0", userId)
            .firstOrNull()?.get("s")?.let { (it as? Number)?.toDouble() ?: 0.0 } ?: 0.0

    fun addUser(username: String, passwordHash: String, role: String = "user", displayName: String = "", inviterId: Long = 0): Long {
        // 生成邀请码
        val code = "QT" + (System.currentTimeMillis() % 1000000000L).toString().padStart(9, '0')
        // ★ v1.166 注册默认免费套餐：plan='free' + quota_limit=免费套餐默认额度(10万) + quota_used=0
        //   避免新用户 quota_limit=0 显示「不限额度」而实际免费套餐是 10 万（对齐产品预期）
        val freeQuota = 100000L  // 对齐 plan_defs free 的 quotaLimit
        stmt(
            "INSERT INTO users (username, password_hash, role, display_name, created_at, inviter_id, invite_code, plan, quota_limit, quota_used) VALUES (?,?,?,?,?,?,?,?,?,?)",
            username, passwordHash, role, displayName, System.currentTimeMillis(), inviterId, code, "free", freeQuota, 0L
        )
        return lastInsertId()
    }

fun updateUserLogin(id: Long) {
        stmt("UPDATE users SET last_login_at=? WHERE id=?", System.currentTimeMillis(), id)
    }
    fun updateUserPassword(id: Long, newHash: String) {
        stmt("UPDATE users SET password_hash=? WHERE id=?", newHash, id)
    }

    // ★ v1.166 补全免费用户额度：扫 plan='free' 且 quota_limit<=0 的用户，补为免费套餐额度（对齐免费版 10 万）
    fun fixFreeUserQuotas(): Int {
        val freeQuota = 100000L  // 对齐 plan_defs free 的 quotaLimit
        val rows = query("SELECT id FROM users WHERE plan='free' AND quota_limit<=0")
        rows.forEach { r ->
            val uid = (r["id"] as? Number)?.toLong() ?: return@forEach
            stmt("UPDATE users SET quota_limit=? WHERE id=? AND plan='free' AND quota_limit<=0", freeQuota, uid)
        }
        return rows.size
    }

    fun deleteUser(id: Long) {
        stmt("DELETE FROM users WHERE id=?", id)
    }

    /** 更新用户资料（昵称/角色/额度/绑定模型/权限）★v1.192 增加佣金比例 */
    fun updateUser(user: User) {
        val bindModels = kotlinx.serialization.json.Json.encodeToString(user.bindModels)
        val permissions = kotlinx.serialization.json.Json.encodeToString(user.permissions)
        stmt(
            "UPDATE users SET role=?, display_name=?, quota_limit=?, quota_used=?, bind_models=?, permissions=?, plan=?, plan_expire_at=?, commission_rate=? WHERE id=?",
            user.role, user.displayName, user.quotaLimit, user.quotaUsed, bindModels, permissions, user.plan, user.planExpireAt, user.commissionRate, user.id
        )
    }

    /** 用户额度增加使用量（返回是否超额，超额则拒绝） */
    fun consumeQuota(userId: Long, tokens: Long): Boolean {
        val user = getUserById(userId) ?: return false
        if (user.quotaLimit <= 0) return true  // 不限额度
        if (user.quotaUsed + tokens > user.quotaLimit) return false  // 超额
        stmt("UPDATE users SET quota_used = quota_used + ? WHERE id=?", tokens, userId)
        return true
    }

    // ============ 商业化：余额/充值/扣费 ============

    /** 写余额账单流水（充值/扣费/返佣） */
    fun addBalanceLog(userId: Long, type: String, amount: Double, remark: String) {
        val bal = getUserBalance(userId)
        stmt("INSERT INTO balance_log (user_id,type,amount,balance_after,remark,created_at) VALUES (?,?,?,?,?,?)",
            userId, type, amount, bal, remark, System.currentTimeMillis())
    }

    /** 查询某用户余额账单（按时间倒序） */
    fun getBalanceLogs(userId: Long, limit: Int = 100): List<Map<String, Any?>> =
        query("SELECT * FROM balance_log WHERE user_id=? ORDER BY created_at DESC LIMIT $limit", userId).map { row ->
            mapOf(
                "id" to ((row["id"] as Number).toLong()),
                "type" to (row["type"] as? String ?: ""),
                "amount" to ((row["amount"] as? Number)?.toDouble() ?: 0.0),
                "balanceAfter" to ((row["balance_after"] as? Number)?.toDouble() ?: 0.0),
                "remark" to (row["remark"] as? String ?: ""),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0)
            )
        }

    /** 充值（增加余额 + 累计充值 + 给邀请人返佣 + 记流水） */
    fun rechargeBalance(userId: Long, amount: Double): Boolean {
        val user = getUserById(userId) ?: return false
        if (amount < 0) return false
        stmt("UPDATE users SET balance = balance + ?, total_recharge = total_recharge + ? WHERE id=?", amount, amount, userId)
        addBalanceLog(userId, "recharge", amount, "余额充值")
        // 分销返佣：邀请人获得 amount * commissionRate 佣金
        if (user.inviterId > 0 && user.inviterId != userId) {
            val inviter = getUserById(user.inviterId)
            if (inviter != null) {
                val commission = amount * (inviter.commissionRate.takeIf { it in 0.0..1.0 } ?: 0.1)
                if (commission > 0) {
                    stmt("UPDATE users SET balance = balance + ? WHERE id=?", commission, user.inviterId)
                    addBalanceLog(user.inviterId, "commission", commission, "下级 ${user.username} 充值返佣")
                }
            }
        }
        return true
    }

    /** 管理员手动扣款（余额扣减，扣成负数也允许标记欠费） */
    fun deductBalanceAdmin(userId: Long, amount: Double): Boolean {
        if (amount <= 0) return false
        stmt("UPDATE users SET balance = balance - ? WHERE id=?", amount, userId)
        addBalanceLog(userId, "admin_deduct", -amount, "管理员扣款")
        return true
    }

    /** ★ v1.107 管理员直接设置余额（精确值） + 累计充值（后台可改） */
    fun setUserBalance(userId: Long, newBalance: Double): Boolean {
        if (newBalance < 0) return false
        val user = getUserById(userId) ?: return false
        val diff = newBalance - user.balance
        stmt("UPDATE users SET balance = ? WHERE id=?", newBalance, userId)
        addBalanceLog(userId, "admin_deduct", diff, if (diff >= 0) "管理员调整余额" else "管理员调整余额")
        return true
    }

    /** ★ v1.107 管理员直接设置累计充值（后台可改） */
    fun setUserTotalRecharge(userId: Long, newTotal: Double): Boolean {
        if (newTotal < 0) return false
        stmt("UPDATE users SET total_recharge = ? WHERE id=?", newTotal, userId)
        return true
    }

    /** 扣费：从余额扣款（精确到分；余额不足返回 false，不允许出现负数）★v1.107 备注带模型名便于对账 */
    fun deductBalance(userId: Long, amount: Double, remark: String = "模型调用扣费"): Boolean {
        if (amount <= 0) return true
        val user = getUserById(userId) ?: return false
        // 用 BigDecimal 精确计算；余额不足则拒绝（不允许负数）
        val bal = BigDecimal(user.balance)
        val amt = BigDecimal(amount)
        if (bal.compareTo(amt) < 0) return false  // 余额不足
        val newBal = bal.subtract(amt)
        stmt("UPDATE users SET balance = ? WHERE id=?", newBal.toDouble(), userId)
        addBalanceLog(userId, "consume", -amount, remark)
        return true
    }

    // ============ ★ v1.296 额度体系：免费额度 → 订阅额度 → 套餐额度 → 余额（需开关） ============
    //  ★ 设计原则：零数据迁移。
    //   - plan='free' 用户的 users.quota_limit/quota_used 就是其「免费额度」（老语义不变，全站展示不受影响）
    //   - plan!='free'（付费套餐）用户的免费额度独立记账在 gateway_config（user:{id}:free_quota_*），默认取 plan_defs free 的值

    /** 免费套餐默认额度（plan_defs.free 的 quotaLimit，兜底 10 万） */
    private fun defaultFreeQuota(): Long =
        (runCatching { getPlanDef("free") }.getOrNull()?.get("quotaLimit") as? Number)?.toLong() ?: 100000L

    /** 免费额度 (总额, 已用)。free 套餐走 users 表；付费套餐走 user_config 独立记账 */
    fun getFreeQuota(userId: Long): Pair<Long, Long> {
        val u = getUserById(userId) ?: return 0L to 0L
        if (u.plan.isBlank() || u.plan == "free") {
            // ★ v1.296b 免费套餐：quota_limit>0 直接就是免费额度（老语义）
            if (u.quotaLimit > 0) return u.quotaLimit to u.quotaUsed.coerceAtLeast(0L)
            // quota_limit=0：需区分「从未初始化」与「管理员显式设为 0」
            val inited = getUserConfig(userId, "free_quota_inited", "")
            if (inited == "1") return 0L to 0L
            val init = defaultFreeQuota()
            setUserConfig(userId, "free_quota_inited", "1")
            stmt("UPDATE users SET quota_limit=? WHERE id=?", init, userId)
            return init to u.quotaUsed.coerceAtLeast(0L)
        }
        // 付费套餐用户：免费额度独立配置（首次读取用默认值，标记已初始化以便展示）
        val inited = getUserConfig(userId, "free_quota_inited", "")
        if (inited != "1") {
            setUserConfig(userId, "free_quota_limit", defaultFreeQuota().toString())
            setUserConfig(userId, "free_quota_used", "0")
            setUserConfig(userId, "free_quota_inited", "1")
            return defaultFreeQuota() to 0L
        }
        val limit = getUserConfig(userId, "free_quota_limit", "0").toLongOrNull() ?: 0L
        val used = getUserConfig(userId, "free_quota_used", "0").toLongOrNull() ?: 0L
        return limit to used
    }

    /** 管理员设置某用户免费额度（0 = 无免费额度；free 套餐改 users 表，付费套餐改独立记账） */
    fun setFreeQuotaLimit(userId: Long, newLimit: Long): Boolean {
        val u = getUserById(userId) ?: return false
        val lim = newLimit.coerceAtLeast(0L)
        if (u.plan.isBlank() || u.plan == "free") {
            val used = u.quotaUsed.coerceAtLeast(0L)
            stmt("UPDATE users SET quota_limit=?, quota_used=? WHERE id=?", lim, if (used > lim) lim else used, userId)
            // ★ v1.296b 打上已初始化标记：显式设为 0 后不会被「默认免费额度」回填
            setUserConfig(userId, "free_quota_inited", "1")
            return true
        }
        val used = getUserConfig(userId, "free_quota_used", "0").toLongOrNull() ?: 0L
        setUserConfig(userId, "free_quota_limit", lim.toString())
        if (used > lim) setUserConfig(userId, "free_quota_used", lim.toString())
        setUserConfig(userId, "free_quota_inited", "1")
        return true
    }

    /** 扣免费额度，返回实际扣掉的 token 数 */
    fun consumeFreeQuota(userId: Long, tokens: Long): Long {
        if (tokens <= 0) return 0
        val u = getUserById(userId) ?: return 0
        val (limit, used) = getFreeQuota(userId)
        if (limit <= 0) return 0
        val left = (limit - used).coerceAtLeast(0L)
        if (left <= 0) return 0
        val take = minOf(left, tokens)
        if (u.plan.isBlank() || u.plan == "free") {
            stmt("UPDATE users SET quota_used = quota_used + ? WHERE id=?", take, userId)
        } else {
            setUserConfig(userId, "free_quota_used", (used + take).toString())
        }
        return take
    }

    /** 付费套餐额度剩余（free 套餐的额度已算作免费额度，此处返回 0，避免重复计算）
     *  ★ v1.296 只认 plan_defs 中真实存在的付费套餐 code；'sub' 等临时标识不计套餐额度
     *    （订阅包额度已在 model_subscriptions 单独核算，重复计算等于白送额度） */
    fun getPlanQuotaLeft(user: User): Long {
        val code = user.plan
        if (code.isBlank() || code == "free") return 0
        if (user.quotaLimit <= 0) return 0
        // 必须是后台真实配置过的套餐，否则视为脏标识不作数
        val def = runCatching { getPlanDef(code) }.getOrNull() ?: return 0
        if (def.isEmpty()) return 0
        return (user.quotaLimit - user.quotaUsed).coerceAtLeast(0L)
    }

    /** 该用户在某模型上的有效订阅额度剩余（跨服务商，仅统计该 modelId；modelId 为空则统计全部） */
    fun getTotalAvailableSubQuota(userId: Long, modelId: String = ""): Long {
        val now = System.currentTimeMillis()
        val rows = if (modelId.isBlank())
            query("SELECT quota_limit, quota_used FROM model_subscriptions WHERE user_id=? AND enabled=1 AND quota_used<quota_limit AND (expire_at=0 OR expire_at>?)", userId, now)
        else
            query("SELECT quota_limit, quota_used FROM model_subscriptions WHERE user_id=? AND model_id=? AND enabled=1 AND quota_used<quota_limit AND (expire_at=0 OR expire_at>?)", userId, modelId, now)
        return rows.sumOf { r ->
            (((r["quota_limit"] as? Number)?.toLong() ?: 0L) - ((r["quota_used"] as? Number)?.toLong() ?: 0L)).coerceAtLeast(0L)
        }
    }

    /** ★ 额度用完是否允许继续扣余额（个人中心开关，默认关闭） */
    fun isBalanceDebitAllowed(userId: Long): Boolean =
        getUserConfig(userId, "allow_debit_balance", "0") == "1"

    fun setBalanceDebitAllowed(userId: Long, allow: Boolean) {
        setUserConfig(userId, "allow_debit_balance", if (allow) "1" else "0")
    }

    /** 额度总览（个人中心展示 + 管理端查看） */
    fun getUserQuotaOverview(userId: Long): Map<String, Any?> {
        val u = getUserById(userId) ?: return emptyMap()
        val (freeLimit, freeUsed) = getFreeQuota(userId)
        val freeLeft = (freeLimit - freeUsed).coerceAtLeast(0L)
        val planLeft = getPlanQuotaLeft(u)
        // ★ v1.296 套餐额度展示与实扣口径一致：脏标识（如 'sub'）无真实套餐额度，展示 0
        val planIsReal = planLeft > 0
        val subLeft = runCatching { getTotalAvailableSubQuota(userId) }.getOrDefault(0L)
        val allowDebit = isBalanceDebitAllowed(userId)
        val totalLeft = freeLeft + planLeft + subLeft
        return mapOf(
            "freeQuotaLimit" to freeLimit,
            "freeQuotaUsed" to freeUsed,
            "freeQuotaLeft" to freeLeft,
            "planQuotaLimit" to (if (planIsReal) u.quotaLimit else 0L),
            "planQuotaUsed" to (if (planIsReal) u.quotaUsed else 0L),
            "planQuotaLeft" to planLeft,
            "subQuotaLeft" to subLeft,
            "totalQuotaLeft" to totalLeft,
            "balance" to u.balance,
            "allowDebitBalance" to allowDebit,
            "plan" to u.plan,
            "planExpireAt" to u.planExpireAt,
            "canUsePaid" to (totalLeft > 0 || (allowDebit && u.balance > 0) || u.role == "admin")
        )
    }

    /** 该用户当前是否还能调用**指定模型**（免费额度 / 该模型订阅额度 / 套餐额度 / 允许扣余额且有余额） */
    fun canUsePaidModel(user: User, modelId: String = ""): Boolean {
        if (user.role == "admin") return true
        val (freeLimit, freeUsed) = getFreeQuota(user.id)
        if ((freeLimit - freeUsed) > 0) return true
        if (getPlanQuotaLeft(user) > 0) return true
        val subLeft = if (modelId.isBlank()) getTotalAvailableSubQuota(user.id)
                      else getTotalAvailableSubQuota(user.id, modelId)
        if (subLeft > 0) return true
        if (isBalanceDebitAllowed(user.id) && user.balance > 0) return true
        return false
    }

    /** ★ v1.296 统一扣费入口：扣费优先级严格为
     *  ① 免费额度（free 套餐走 users 表；付费套餐走独立记账）
     *  ② 该模型订阅额度（用户买的额度包，与具体模型绑定）
     *  ③ 付费套餐额度（users.quota_limit/quota_used，仅 plan!=free）
     *  ④ 余额（★需用户在个人中心开启「额度用完扣余额」，默认关闭）
     *  返回实际从余额扣走的金额（0 = 全部由额度抵扣 / 余额开关关闭 / 免费模型 / 管理员）。
     *  绝不产生负余额：余额不足时整笔跳过。 */
    fun chargeUsage(user: User, providerId: Long, modelId: String, tokens: Long, cost: Double, remark: String): Double {
        // 免费模型（cost<=0，含单价 -1 永久免费）：不扣额度也不扣余额
        if (cost <= 0) return 0.0
        // ★ v1.296 管理员不参与计费（无需订阅，但保留全站额度管理能力）
        if (user.role == "admin") return 0.0
        val totalTokens = if (tokens > 0) tokens else 1L
        var remain = if (tokens > 0) tokens else 0L

        // ① 免费额度（先吃免费，扣完才动付费）
        if (remain > 0) {
            val usedFree = runCatching { consumeFreeQuota(user.id, remain) }.getOrDefault(0L)
            if (usedFree > 0) remain -= usedFree
        }
        // ② 该模型订阅额度（仅付费调用消耗，免费调用不吃用户买的包）
        if (remain > 0) {
            val usedSub = runCatching { consumeModelSubQuota(user.id, providerId, modelId, remain) }.getOrDefault(0L)
            if (usedSub > 0) remain -= usedSub
        }
        // ③ 付费套餐额度（重读用户，避免调用方持有陈旧 quotaUsed）
        if (remain > 0) {
            val fresh = runCatching { getUserById(user.id) }.getOrNull() ?: user
            val left = getPlanQuotaLeft(fresh)
            if (left > 0) {
                val take = minOf(left, remain)
                stmt("UPDATE users SET quota_used = quota_used + ? WHERE id=?", take, user.id)
                remain -= take
            }
        }
        // ④ 余额（★开关关闭时绝不自动扣款，宁可让调用方提示用户充值/开开关）
        if (remain > 0 && isBalanceDebitAllowed(user.id)) {
            val balCost = if (remain >= totalTokens) cost else cost * remain.toDouble() / totalTokens.toDouble()
            if (balCost > 0 && deductBalance(user.id, balCost, remark)) return balCost
        }
        return 0.0
    }

    /** ★ v1.192 消费分佣①：下级消费后给上级（inviter_id）返佣。
     *  在 deductBalance 成功后调用；按上级自己的 commissionRate 比例（默认10%）。
     *  上级不存在/是自己/比例为0 → 不派佣。返回是否派佣成功。 */
    fun payConsumeCommission(childId: Long, amount: Double, remark: String = ""): Boolean {
        if (amount <= 0) return false
        val child = getUserById(childId) ?: return false
        val inviterId = child.inviterId
        if (inviterId <= 0 || inviterId == childId) return false
        val inviter = getUserById(inviterId) ?: return false
        val rate = inviter.commissionRate.takeIf { it in 0.0..1.0 } ?: 0.1
        val commission = amount * rate
        if (commission <= 0) return false
        stmt("UPDATE users SET balance = balance + ? WHERE id=?", commission, inviterId)
        addBalanceLog(inviterId, "commission", commission, "下级 ${child.username} 消费返佣${if (remark.isBlank()) "" else "（$remark）"}")
        return true
    }

    /** ★ v1.192 消费分佣②：别人用了某用户添加的模型（model.ownerId>0），给归属者分成。
     *  只在实际消费用户 != 归属者时派佣；按归属者自己的 commissionRate 比例。 */
    fun payModelOwnerShare(ownerId: Long, consumerId: Long, amount: Double, modelName: String): Boolean {
        if (amount <= 0 || ownerId <= 0 || ownerId == consumerId) return false
        val owner = getUserById(ownerId) ?: return false
        val rate = owner.commissionRate.takeIf { it in 0.0..1.0 } ?: 0.1
        val share = amount * rate
        if (share <= 0) return false
        stmt("UPDATE users SET balance = balance + ? WHERE id=?", share, ownerId)
        addBalanceLog(ownerId, "commission", share, "模型归属分成·${modelName}")
        return true
    }

    /** 查询用户余额 */
    fun getUserBalance(userId: Long): Double = getUserById(userId)?.balance ?: 0.0

    // ============ v1.143 充值卡密 ============
    /** 批量生成卡密（返回生成的明文卡密列表）
     *  ★ v1.299 kind=balance（余额卡，用 amount）/ model_quota（模型额度卡，用 modelId+quotaTokens+validDays） */
    fun genRechargeCards(amount: Double, count: Int, batch: String, createdBy: Long,
                         kind: String = "balance", modelId: String = "", providerId: Long = 0L,
                         quotaTokens: Long = 0L, validDays: Int = 0): List<String> {
        val list = mutableListOf<String>()
        val chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        val rnd = java.util.Random()
        for (i in 1..count.coerceIn(1, 500)) {
            val sb = StringBuilder()
            for (j in 1..16) sb.append(chars[rnd.nextInt(chars.length)])
            val code = "QT" + sb.toString()
            try {
                stmt("INSERT INTO recharge_cards (code,amount,batch,created_by,created_at,kind,model_id,provider_id,quota_tokens,valid_days) VALUES (?,?,?,?,?,?,?,?,?,?)",
                    code, amount, batch, createdBy, System.currentTimeMillis(), kind, modelId, providerId, quotaTokens, validDays)
                list.add(code)
            } catch (_: Exception) {}
        }
        return list
    }
    /** 卡密列表（管理员） */
    fun getRechargeCards(batch: String = "", limit: Int = 200): List<Map<String, Any?>> {
        val sql = if (batch.isBlank()) "SELECT * FROM recharge_cards ORDER BY created_at DESC LIMIT $limit"
                  else "SELECT * FROM recharge_cards WHERE batch=? ORDER BY created_at DESC LIMIT $limit"
        val rows = if (batch.isBlank()) query(sql) else query(sql, batch)
        return rows.map { row ->
            mapOf(
                "code" to (row["code"] as? String ?: ""),
                "amount" to ((row["amount"] as? Number)?.toDouble() ?: 0.0),
                "batch" to (row["batch"] as? String ?: ""),
                "usedBy" to ((row["used_by"] as? Number)?.toLong() ?: 0L),
                "usedAt" to ((row["used_at"] as? Number)?.toLong() ?: 0L),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0L),
                "kind" to ((row["kind"] as? String) ?: "balance"),
                "modelId" to ((row["model_id"] as? String) ?: ""),
                "providerId" to ((row["provider_id"] as? Number)?.toLong() ?: 0L),
                "quotaTokens" to ((row["quota_tokens"] as? Number)?.toLong() ?: 0L),
                "validDays" to ((row["valid_days"] as? Number)?.toInt() ?: 0)
            )
        }
    }
    /** ★ v1.299 删除卡密（支持批量；已用的也可删） */
    fun deleteRechargeCards(codes: List<String>): Int {
        if (codes.isEmpty()) return 0
        var n = 0
        codes.forEach { c ->
            val code = c.trim()
            if (code.isNotEmpty()) {
                try { stmt("DELETE FROM recharge_cards WHERE code=?", code); n++ } catch (_: Exception) {}
            }
        }
        return n
    }
    /** 兑换卡密：成功返回充值金额，失败返回 null（无效/已用）
     *  ★ v1.299 对于 model_quota 类型卡密，直接为用户开通对应模型额度包，返回值 0.0（不增加余额） */
    fun redeemRechargeCard(code: String, userId: Long): Double? =
        redeemRechargeCardEx(code, userId)?.first

    /** ★ v1.299 兑换卡密扩展：返回 (金额, 提示语)。model_quota 卡直接开通模型额度，金额记 0 */
    fun redeemRechargeCardEx(code: String, userId: Long): Pair<Double, String>? {
        val c = code.trim().uppercase()
        val rows = query("SELECT * FROM recharge_cards WHERE code=?", c)
        val row = rows.firstOrNull() ?: return null
        val usedBy = (row["used_by"] as? Number)?.toLong() ?: 0L
        if (usedBy > 0) return null
        val kind = (row["kind"] as? String) ?: "balance"
        val amount = (row["amount"] as? Number)?.toDouble() ?: 0.0
        // 占位兑换（防并发）
        stmt("UPDATE recharge_cards SET used_by=?, used_at=? WHERE code=? AND used_by=0",
            userId, System.currentTimeMillis(), c)
        val after = query("SELECT used_by FROM recharge_cards WHERE code=?", c).firstOrNull()
        if ((after?.get("used_by") as? Number)?.toLong() != userId) return null

        if (kind == "model_quota") {
            val modelId = (row["model_id"] as? String) ?: ""
            val providerId = (row["provider_id"] as? Number)?.toLong() ?: 0L
            val quotaTokens = (row["quota_tokens"] as? Number)?.toLong() ?: 0L
            val validDays = (row["valid_days"] as? Number)?.toInt() ?: 0
            if (modelId.isNotBlank() && quotaTokens > 0) {
                val now = System.currentTimeMillis()
                val expireAt = if (validDays > 0) now + validDays * 86400_000L else 0L
                try {
                    stmt("INSERT INTO model_subscriptions (user_id,pack_id,pack_name,provider_id,model_id,quota_limit,quota_used,price,started_at,expire_at,enabled) VALUES (?,0,?,?,?,?,0,0,?,?,1)",
                        userId, "卡密开通·$modelId", providerId, modelId, quotaTokens, now, expireAt)
                } catch (_: Exception) {}
                addBalanceLog(userId, "card", 0.0, "卡密开通模型额度 $modelId ${quotaTokens} tokens（$c）")
                return 0.0 to "已开通 $modelId 额度 ${quotaTokens} tokens"
            }
            return 0.0 to "模型额度卡配置异常，请联系管理员"
        }
        rechargeBalance(userId, amount)
        addBalanceLog(userId, "card", amount, "卡密充值 " + c)
        return amount to "充值 ¥${"%.2f".format(amount)} 成功"
    }

    // ============ v1.146 套餐定义（管理员可自定义增删改） ============
    fun getPlanDefs(onlyEnabled: Boolean = false): List<Map<String, Any?>> {
        val sql = if (onlyEnabled) "SELECT * FROM plan_defs WHERE enabled=1 ORDER BY sort ASC, price ASC"
                  else "SELECT * FROM plan_defs ORDER BY sort ASC, price ASC"
        // ★ v1.299 套餐用户数实时同步：按 users.plan 统计（仅真实套餐 code 计入；脏标识不计）
        val planCounts = runCatching {
            query("SELECT plan, COUNT(*) AS c FROM users GROUP BY plan").associate {
                ((it["plan"] as? String) ?: "") to ((it["c"] as? Number)?.toInt() ?: 0)
            }
        }.getOrElse { emptyMap() }
        return query(sql).map { row ->
            val code = row["code"] as? String ?: ""
            mapOf(
                "code" to code,
                "name" to (row["name"] as? String ?: ""),
                "price" to ((row["price"] as? Number)?.toDouble() ?: 0.0),
                "months" to ((row["months"] as? Number)?.toInt() ?: 1),
                "quotaLimit" to ((row["quota_limit"] as? Number)?.toLong() ?: 0L),
                "rateQps" to ((row["rate_qps"] as? Number)?.toInt() ?: 60),
                "rateDaily" to ((row["rate_daily"] as? Number)?.toInt() ?: 10000),
                "intro" to (row["intro"] as? String ?: ""),
                "sort" to ((row["sort"] as? Number)?.toInt() ?: 0),
                "enabled" to (((row["enabled"] as? Number)?.toInt() ?: 1) == 1),
                "builtin" to (((row["builtin"] as? Number)?.toInt() ?: 0) == 1),
                // ★ v1.299 该套餐当前用户数（前端套餐管理显示/排序用）
                "userCount" to (planCounts[code] ?: 0)
            )
        }
    }
    fun getPlanDef(code: String): Map<String, Any?>? = getPlanDefs().firstOrNull { it["code"] == code }
    fun upsertPlanDef(code: String, name: String, price: Double, months: Int, quotaLimit: Long, rateQps: Int, rateDaily: Int, intro: String, sort: Int, enabled: Boolean) {
        val exist = query("SELECT code FROM plan_defs WHERE code=?", code).isNotEmpty()
        if (exist) {
            stmt("UPDATE plan_defs SET name=?,price=?,months=?,quota_limit=?,rate_qps=?,rate_daily=?,intro=?,sort=?,enabled=?,updated_at=? WHERE code=?",
                name, price, months, quotaLimit, rateQps, rateDaily, intro, sort, if (enabled) 1 else 0, System.currentTimeMillis(), code)
        } else {
            stmt("INSERT INTO plan_defs (code,name,price,months,quota_limit,rate_qps,rate_daily,intro,sort,enabled,builtin,updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                code, name, price, months, quotaLimit, rateQps, rateDaily, intro, sort, if (enabled) 1 else 0, 0, System.currentTimeMillis())
        }
    }
    fun deletePlanDef(code: String): Boolean {
        val row = query("SELECT builtin FROM plan_defs WHERE code=?", code).firstOrNull() ?: return false
        if (((row["builtin"] as? Number)?.toInt() ?: 0) == 1) return false  // 内置不可删
        stmt("DELETE FROM plan_defs WHERE code=?", code)
        return true
    }

    // ============ ★ v1.292 单模型订阅额度（model_sub_packs 货架 / model_subscriptions 已购） ============

    private fun rowToPack(row: Map<String, Any?>): Map<String, Any?> = mapOf(
        "id" to ((row["id"] as? Number)?.toLong() ?: 0L),
        "name" to (row["name"] as? String ?: ""),
        "providerId" to ((row["provider_id"] as? Number)?.toLong() ?: 0L),
        "modelId" to (row["model_id"] as? String ?: ""),
        "quotaLimit" to ((row["quota_limit"] as? Number)?.toLong() ?: 0L),
        "price" to ((row["price"] as? Number)?.toDouble() ?: 0.0),
        "days" to ((row["days"] as? Number)?.toInt() ?: 30),
        "intro" to (row["intro"] as? String ?: ""),
        "enabled" to (((row["enabled"] as? Number)?.toInt() ?: 1) == 1),
        "sort" to ((row["sort"] as? Number)?.toInt() ?: 0)
    )

    /** 订阅货架列表（onlyEnabled=true 时只返回上架包） */
    fun getSubPacks(onlyEnabled: Boolean = false): List<Map<String, Any?>> {
        val sql = if (onlyEnabled) "SELECT * FROM model_sub_packs WHERE enabled=1 ORDER BY sort ASC, price ASC, id ASC"
                  else "SELECT * FROM model_sub_packs ORDER BY sort ASC, price ASC, id ASC"
        return query(sql).map { rowToPack(it) }
    }

    fun getSubPack(id: Long): Map<String, Any?>? =
        query("SELECT * FROM model_sub_packs WHERE id=?", id).firstOrNull()?.let { rowToPack(it) }

    /** 新建/编辑订阅货架包（id=0 为新建），返回包 id */
    fun upsertSubPack(id: Long, name: String, providerId: Long, modelId: String, quotaLimit: Long,
                      price: Double, days: Int, intro: String, enabled: Boolean, sort: Int): Long {
        if (id > 0) {
            stmt("UPDATE model_sub_packs SET name=?,provider_id=?,model_id=?,quota_limit=?,price=?,days=?,intro=?,enabled=?,sort=? WHERE id=?",
                name, providerId, modelId, quotaLimit, price, days, intro, if (enabled) 1 else 0, sort, id)
            return id
        }
        stmt("INSERT INTO model_sub_packs (name,provider_id,model_id,quota_limit,price,days,intro,enabled,sort,created_at) VALUES (?,?,?,?,?,?,?,?,?,?)",
            name, providerId, modelId, quotaLimit, price, days, intro, if (enabled) 1 else 0, sort, System.currentTimeMillis())
        return lastInsertId()
    }

    fun deleteSubPack(id: Long): Boolean {
        if (query("SELECT id FROM model_sub_packs WHERE id=?", id).isEmpty()) return false
        stmt("DELETE FROM model_sub_packs WHERE id=?", id)
        return true
    }

    /** 用户购买订阅包（扣余额 + 生成订阅实例）。返回订阅 id，失败返回 -1 */
    fun purchaseSubPack(userId: Long, packId: Long, selfPay: Boolean = true): Long {
        val pack = getSubPack(packId) ?: return -1
        if (pack["enabled"] != true) return -1
        val price = (pack["price"] as? Number)?.toDouble() ?: 0.0
        val name = pack["name"] as? String ?: ""
        if (selfPay && price > 0) {
            if (!deductBalance(userId, price, "购买模型订阅·$name")) return -1
        }
        val now = System.currentTimeMillis()
        val days = (pack["days"] as? Number)?.toInt() ?: 30
        val expireAt = if (days <= 0) 0L else now + days * 24L * 3600 * 1000
        stmt("INSERT INTO model_subscriptions (user_id,pack_id,pack_name,provider_id,model_id,quota_limit,quota_used,price,started_at,expire_at,enabled) VALUES (?,?,?,?,?,?,?,?,?,?,1)",
            userId, packId, name,
            (pack["providerId"] as? Number)?.toLong() ?: 0L,
            pack["modelId"] as? String ?: "",
            (pack["quotaLimit"] as? Number)?.toLong() ?: 0L,
            0L, price, now, expireAt)
        val subId = lastInsertId()
        addOpLog(userId, getUserById(userId)?.username ?: "", "购买模型订阅", "$name（¥$price，额度${pack["quotaLimit"]}）", "")
        return subId
    }

    /** 某用户全部订阅（含已用完/过期，供用户中心展示） */
    fun getUserSubscriptions(userId: Long): List<Map<String, Any?>> =
        query("SELECT * FROM model_subscriptions WHERE user_id=? ORDER BY id DESC", userId).map { row ->
            mapOf(
                "id" to ((row["id"] as? Number)?.toLong() ?: 0L),
                "packId" to ((row["pack_id"] as? Number)?.toLong() ?: 0L),
                "packName" to (row["pack_name"] as? String ?: ""),
                "providerId" to ((row["provider_id"] as? Number)?.toLong() ?: 0L),
                "modelId" to (row["model_id"] as? String ?: ""),
                "quotaLimit" to ((row["quota_limit"] as? Number)?.toLong() ?: 0L),
                "quotaUsed" to ((row["quota_used"] as? Number)?.toLong() ?: 0L),
                "quotaLeft" to (((row["quota_limit"] as? Number)?.toLong() ?: 0L) - ((row["quota_used"] as? Number)?.toLong() ?: 0L)).coerceAtLeast(0L),
                "price" to ((row["price"] as? Number)?.toDouble() ?: 0.0),
                "startedAt" to ((row["started_at"] as? Number)?.toLong() ?: 0L),
                "expireAt" to ((row["expire_at"] as? Number)?.toLong() ?: 0L),
                "enabled" to (((row["enabled"] as? Number)?.toInt() ?: 1) == 1)
            )
        }

    /** 管理员全量订阅（可选按用户过滤） */
    fun getAllSubscriptions(limit: Int = 200): List<Map<String, Any?>> =
        query("SELECT s.*, u.username AS uname FROM model_subscriptions s LEFT JOIN users u ON u.id=s.user_id ORDER BY s.id DESC LIMIT $limit").map { row ->
            mapOf(
                "id" to ((row["id"] as? Number)?.toLong() ?: 0L),
                "userId" to ((row["user_id"] as? Number)?.toLong() ?: 0L),
                "username" to (row["uname"] as? String ?: ""),
                "packName" to (row["pack_name"] as? String ?: ""),
                "providerId" to ((row["provider_id"] as? Number)?.toLong() ?: 0L),
                "modelId" to (row["model_id"] as? String ?: ""),
                "quotaLimit" to ((row["quota_limit"] as? Number)?.toLong() ?: 0L),
                "quotaUsed" to ((row["quota_used"] as? Number)?.toLong() ?: 0L),
                "price" to ((row["price"] as? Number)?.toDouble() ?: 0.0),
                "expireAt" to ((row["expire_at"] as? Number)?.toLong() ?: 0L)
            )
        }

    // ============ ★ v1.299 管理员管理用户订阅订单（改/删） ============

    /** 管理员修改某条订阅订单（额度上限 / 已用 / 到期时间 / 模型 / 启用状态） */
    fun updateSubscription(subId: Long, patch: Map<String, Any?>): Boolean {
        if (subId <= 0) return false
        val exists = query("SELECT id FROM model_subscriptions WHERE id=?", subId).isNotEmpty()
        if (!exists) return false
        val sets = mutableListOf<String>()
        val args = mutableListOf<Any?>()
        (patch["quotaLimit"] as? Number)?.let { sets.add("quota_limit=?"); args.add(it.toLong().coerceAtLeast(0L)) }
        (patch["quotaUsed"] as? Number)?.let { sets.add("quota_used=?"); args.add(it.toLong().coerceAtLeast(0L)) }
        (patch["expireAt"] as? Number)?.let { sets.add("expire_at=?"); args.add(it.toLong()) }
        (patch["modelId"] as? String)?.takeIf { it.isNotBlank() }?.let { sets.add("model_id=?"); args.add(it) }
        (patch["providerId"] as? Number)?.let { sets.add("provider_id=?"); args.add(it.toLong()) }
        (patch["enabled"])?.let { sets.add("enabled=?"); args.add(if (it == true || it == "true" || it == 1) 1 else 0) }
        (patch["packName"] as? String)?.takeIf { it.isNotBlank() }?.let { sets.add("pack_name=?"); args.add(it) }
        if (sets.isEmpty()) return false
        args.add(subId)
        stmt("UPDATE model_subscriptions SET ${sets.joinToString(",")} WHERE id=?", *args.toTypedArray())
        return true
    }

    /** 管理员删除某条订阅订单 */
    fun deleteSubscription(subId: Long): Boolean {
        if (subId <= 0) return false
        if (query("SELECT id FROM model_subscriptions WHERE id=?", subId).isEmpty()) return false
        stmt("DELETE FROM model_subscriptions WHERE id=?", subId)
        return true
    }

    /** 管理员批量删除订阅订单 */
    fun deleteSubscriptions(ids: List<Long>): Int {
        if (ids.isEmpty()) return 0
        var n = 0
        ids.forEach { if (it > 0 && deleteSubscription(it)) n++ }
        return n
    }

    /** 扣某用户在该模型上的订阅额度，返回实际扣掉（消耗）的 token 数；无可用订阅返回 0 */
    fun consumeModelSubQuota(userId: Long, providerId: Long, modelId: String, tokens: Long): Long {
        if (tokens <= 0) return 0
        val now = System.currentTimeMillis()
        // 优先最早到期（先过期先用），同模型维度：优先精确 provider 匹配，其次同 modelId 任意服务商
        val rows = query(
            "SELECT * FROM model_subscriptions WHERE user_id=? AND model_id=? AND enabled=1 AND quota_used<quota_limit AND (expire_at=0 OR expire_at>?) ORDER BY expire_at ASC, id ASC",
            userId, modelId, now
        )
        var remain = tokens
        var used = 0L
        for (r in rows) {
            if (remain <= 0) break
            val rid = (r["id"] as? Number)?.toLong() ?: continue
            val rProvider = (r["provider_id"] as? Number)?.toLong() ?: 0L
            if (providerId > 0 && rProvider > 0 && rProvider != providerId) continue
            val limit = (r["quota_limit"] as? Number)?.toLong() ?: 0L
            val usedNow = (r["quota_used"] as? Number)?.toLong() ?: 0L
            val left = (limit - usedNow).coerceAtLeast(0L)
            if (left <= 0) continue
            val take = minOf(left, remain)
            stmt("UPDATE model_subscriptions SET quota_used = quota_used + ? WHERE id=?", take, rid)
            used += take
            remain -= take
        }
        return used
    }

    /** 用户在某模型上的可用订阅额度总量（供前置检查/展示） */
    fun getAvailableModelSubQuota(userId: Long, providerId: Long, modelId: String): Long {
        val now = System.currentTimeMillis()
        return query(
            "SELECT * FROM model_subscriptions WHERE user_id=? AND model_id=? AND enabled=1 AND quota_used<quota_limit AND (expire_at=0 OR expire_at>?)",
            userId, modelId, now
        ).sumOf { r ->
            val rProvider = (r["provider_id"] as? Number)?.toLong() ?: 0L
            if (providerId > 0 && rProvider > 0 && rProvider != providerId) 0L
            else (((r["quota_limit"] as? Number)?.toLong() ?: 0L) - ((r["quota_used"] as? Number)?.toLong() ?: 0L)).coerceAtLeast(0L)
        }
    }
    // ============ 人格配置 ============

    fun getPersona(userId: Long): Persona? =
        query("SELECT * FROM persona WHERE user_id=?", userId).firstOrNull()?.let { rowToPersona(it) }

    private fun rowToPersona(it: Map<String, Any?>): Persona = Persona(
        id = (it["id"] as Number).toLong(),
        userId = (it["user_id"] as? Number)?.toLong() ?: 0,
        name = it["name"] as? String ?: "",
        age = it["age"] as? String ?: "",
        personality = it["personality"] as? String ?: "",
        tone = it["tone"] as? String ?: "",
        background = it["background"] as? String ?: "",
        openness = (it["openness"] as? Number)?.toDouble() ?: 0.5,
        conscientiousness = (it["conscientiousness"] as? Number)?.toDouble() ?: 0.5,
        extraversion = (it["extraversion"] as? Number)?.toDouble() ?: 0.5,
        agreeableness = (it["agreeableness"] as? Number)?.toDouble() ?: 0.5,
        neuroticism = (it["neuroticism"] as? Number)?.toDouble() ?: 0.5,
        memoryEnabled = (it["memory_enabled"] as? Number)?.toInt() == 1,
        updatedAt = (it["updated_at"] as? Number)?.toLong() ?: 0
    )

    /** 保存人格配置（不存在则插入） */
    fun savePersona(p: Persona) {
        val now = System.currentTimeMillis()
        val exists = queryOne("SELECT COUNT(*) FROM persona WHERE user_id=?", p.userId) ?: 0
        if (exists > 0) {
            stmt(
                "UPDATE persona SET name=?, age=?, personality=?, tone=?, background=?, openness=?, conscientiousness=?, extraversion=?, agreeableness=?, neuroticism=?, memory_enabled=?, updated_at=? WHERE user_id=?",
                p.name, p.age, p.personality, p.tone, p.background, p.openness, p.conscientiousness, p.extraversion, p.agreeableness, p.neuroticism,
                if (p.memoryEnabled) 1 else 0, now, p.userId
            )
        } else {
            stmt(
                "INSERT INTO persona (user_id,name,age,personality,tone,background,openness,conscientiousness,extraversion,agreeableness,neuroticism,memory_enabled,updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                p.userId, p.name, p.age, p.personality, p.tone, p.background, p.openness, p.conscientiousness, p.extraversion, p.agreeableness, p.neuroticism,
                if (p.memoryEnabled) 1 else 0, now
            )
        }
    }

    // ============ ★ v1.194 知识库（RAG：多库/文档/分块） ============

    /** 全部知识库（按 owner 可见：管理员全部；普通用户=带授权逻辑的） */
    fun getKbBases(ownerId: Long = 0L, includeHidden: Boolean = true): List<Map<String, Any?>> {
        val rows = if (ownerId > 0)
            query("SELECT * FROM kb_bases WHERE owner_id=0 OR owner_id=? OR is_public=1 ORDER BY id", ownerId)
        else query("SELECT * FROM kb_bases ORDER BY id")
        return rows.map { row ->
            val kbId = (row["id"] as Number).toLong()
            mapOf(
                "id" to kbId,
                "name" to (row["name"] as? String ?: ""),
                "description" to (row["description"] as? String ?: ""),
                "ownerId" to ((row["owner_id"] as? Number)?.toLong() ?: 0L),
                "isPublic" to ((row["is_public"] as? Number)?.toInt() == 1),
                "docCount" to ((row["doc_count"] as? Number)?.toInt() ?: 0),
                "chunkCount" to ((row["chunk_count"] as? Number)?.toInt() ?: 0),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0L),
                "updatedAt" to ((row["updated_at"] as? Number)?.toLong() ?: 0L)
            )
        }
    }

    fun getKbBaseById(id: Long): Map<String, Any?>? =
        query("SELECT * FROM kb_bases WHERE id=?", id).firstOrNull()?.let { row ->
            mapOf(
                "id" to (row["id"] as Number).toLong(),
                "name" to (row["name"] as? String ?: ""),
                "description" to (row["description"] as? String ?: ""),
                "ownerId" to ((row["owner_id"] as? Number)?.toLong() ?: 0L),
                "isPublic" to ((row["is_public"] as? Number)?.toInt() == 1),
                "docCount" to ((row["doc_count"] as? Number)?.toInt() ?: 0),
                "chunkCount" to ((row["chunk_count"] as? Number)?.toInt() ?: 0),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0L)
            )
        }

    /** 新建知识库，返回 id */
    fun createKbBase(name: String, description: String, ownerId: Long, isPublic: Boolean): Long {
        val now = System.currentTimeMillis()
        stmt(
            "INSERT INTO kb_bases (name,description,owner_id,is_public,created_at,updated_at) VALUES (?,?,?,?,?,?)",
            name, description, ownerId, if (isPublic) 1 else 0, now, now
        )
        return lastInsertId()
    }

    /** 更新知识库元信息，返回是否成功 */
    fun updateKbBase(id: Long, name: String, description: String, isPublic: Boolean): Boolean {
        val exists = queryOne("SELECT COUNT(*) FROM kb_bases WHERE id=?", id) ?: 0
        if (exists == 0L) return false
        stmt("UPDATE kb_bases SET name=?, description=?, is_public=?, updated_at=? WHERE id=?",
            name, description, if (isPublic) 1 else 0, System.currentTimeMillis(), id)
        return true
    }

    /** 删除知识库（连带删文档和分块） */
    fun deleteKbBase(id: Long) {
        stmt("DELETE FROM kb_chunks WHERE kb_id=?", id)
        stmt("DELETE FROM kb_docs WHERE kb_id=?", id)
        stmt("DELETE FROM kb_bases WHERE id=?", id)
    }

    /** 知识库内文档列表 */
    fun getKbDocs(kbId: Long): List<Map<String, Any?>> =
        query("SELECT * FROM kb_docs WHERE kb_id=? ORDER BY id DESC", kbId).map { row ->
            mapOf(
                "id" to (row["id"] as Number).toLong(),
                "kbId" to kbId,
                "title" to (row["title"] as? String ?: ""),
                "fileName" to (row["file_name"] as? String ?: ""),
                "fileSize" to ((row["file_size"] as? Number)?.toLong() ?: 0L),
                "chunkCount" to ((row["chunk_count"] as? Number)?.toInt() ?: 0),
                "status" to (row["status"] as? String ?: "ok"),
                "error" to (row["error"] as? String ?: ""),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0L)
            )
        }

    /** 新增文档（返回 docId） */
    fun addKbDoc(kbId: Long, title: String, fileName: String, fileSize: Long): Long {
        stmt(
            "INSERT INTO kb_docs (kb_id,title,file_name,file_size,status,created_at) VALUES (?,?,?,?,'ok',?)",
            kbId, title, fileName, fileSize, System.currentTimeMillis()
        )
        return lastInsertId()
    }

    /** 写入文档分块（批量），并更新文档/知识库统计 */
    fun addKbChunks(kbId: Long, docId: Long, chunks: List<String>, chunkSize: Int = 500) {
        chunks.forEachIndexed { i, c ->
            if (c.isNotBlank()) {
                stmt("INSERT INTO kb_chunks (kb_id,doc_id,chunk_index,content,tokens,created_at) VALUES (?,?,?,?,?,?)",
                    kbId, docId, i, c.take(chunkSize * 3), com.qitong.gateway.kb.KBEngine.estimateTokens(c), System.currentTimeMillis())
            }
        }
        // 更新统计
        val ck = queryOne("SELECT COUNT(*) FROM kb_chunks WHERE doc_id=?", docId) ?: 0
        val ckAll = queryOne("SELECT COUNT(*) FROM kb_chunks WHERE kb_id=?", kbId) ?: 0
        val dc = queryOne("SELECT COUNT(*) FROM kb_docs WHERE kb_id=?", kbId) ?: 0
        stmt("UPDATE kb_docs SET chunk_count=? WHERE id=?", ck, docId)
        stmt("UPDATE kb_bases SET doc_count=?, chunk_count=?, updated_at=? WHERE id=?", dc, ckAll, System.currentTimeMillis(), kbId)
    }

    /** 删除单个文档（连带分块 + 更新统计） */
    // ============ ★ v1.247 消息渠道（飞书/钉钉/Slack/Discord/自定义 Webhook） ============

    fun ensureChannelTable() {
        runCatching { stmt("CREATE TABLE IF NOT EXISTS channels (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, type TEXT NOT NULL, webhook_url TEXT NOT NULL DEFAULT '', secret TEXT NOT NULL DEFAULT '', ai_enabled INTEGER NOT NULL DEFAULT 1, created_at INTEGER NOT NULL)") }
    }

    fun getChannels(): List<Map<String, Any?>> = runCatching {
        ensureChannelTable()
        query("SELECT * FROM channels ORDER BY id DESC").map { r ->
            mapOf(
                "id" to ((r["id"] as Number).toLong()),
                "name" to (r["name"] as? String ?: ""),
                "type" to (r["type"] as? String ?: "custom"),
                "webhookUrl" to (r["webhook_url"] as? String ?: ""),
                "secret" to (r["secret"] as? String ?: ""),
                "aiEnabled" to ((r["ai_enabled"] as? Number)?.toInt() == 1),
                "createdAt" to ((r["created_at"] as? Number)?.toLong() ?: 0L)
            )
        }
    }.getOrDefault(emptyList())

    fun getChannelById(id: Long): Map<String, Any?>? = getChannels().firstOrNull { (it["id"] as Long) == id }

    fun saveChannel(id: Long, name: String, type: String, webhookUrl: String, secret: String, aiEnabled: Boolean): Long {
        ensureChannelTable()
        return if (id > 0) {
            stmt("UPDATE channels SET name=?, type=?, webhook_url=?, secret=?, ai_enabled=? WHERE id=?", name, type, webhookUrl, secret, if (aiEnabled) 1 else 0, id)
            id
        } else {
            stmt("INSERT INTO channels (name,type,webhook_url,secret,ai_enabled,created_at) VALUES (?,?,?,?,?,?)", name, type, webhookUrl, secret, if (aiEnabled) 1 else 0, System.currentTimeMillis())
            lastInsertId()
        }
    }

    fun deleteChannel(id: Long) { ensureChannelTable(); stmt("DELETE FROM channels WHERE id=?", id) }

    fun ensureChannelScheduleTable() {
        runCatching { stmt("CREATE TABLE IF NOT EXISTS channel_schedules (id INTEGER PRIMARY KEY AUTOINCREMENT, channel_id INTEGER NOT NULL, name TEXT NOT NULL, cron TEXT NOT NULL, content TEXT NOT NULL DEFAULT '', ai_prompt TEXT NOT NULL DEFAULT '', target_type TEXT NOT NULL DEFAULT 'channel', target_id TEXT NOT NULL DEFAULT '', enabled INTEGER NOT NULL DEFAULT 1, last_run INTEGER NOT NULL DEFAULT 0, created_at INTEGER NOT NULL)") }
        runCatching { stmt("ALTER TABLE channel_schedules ADD COLUMN ai_prompt TEXT NOT NULL DEFAULT ''") }
        runCatching { stmt("ALTER TABLE channel_schedules ADD COLUMN target_type TEXT NOT NULL DEFAULT 'channel'") }
        runCatching { stmt("ALTER TABLE channel_schedules ADD COLUMN target_id TEXT NOT NULL DEFAULT ''") }
    }

    fun getChannelSchedules(channelId: Long = 0L): List<Map<String, Any?>> = runCatching {
        ensureChannelScheduleTable()
        val sql = if (channelId > 0) "SELECT * FROM channel_schedules WHERE channel_id=? ORDER BY id" else "SELECT * FROM channel_schedules ORDER BY id"
        val rs = if (channelId > 0) query(sql, channelId) else query(sql)
        rs.map { r ->
            mapOf(
                "id" to ((r["id"] as Number).toLong()),
                "channelId" to ((r["channel_id"] as Number).toLong()),
                "name" to (r["name"] as? String ?: ""),
                "cron" to (r["cron"] as? String ?: ""),
                "content" to (r["content"] as? String ?: ""),
                "aiPrompt" to (r["ai_prompt"] as? String ?: ""),
                "targetType" to (r["target_type"] as? String ?: "channel"),
                "targetId" to (r["target_id"] as? String ?: ""),
                "enabled" to ((r["enabled"] as? Number)?.toInt() == 1),
                "lastRun" to ((r["last_run"] as? Number)?.toLong() ?: 0L)
            )
        }
    }.getOrDefault(emptyList())

    fun saveChannelSchedule(id: Long, channelId: Long, name: String, cron: String, content: String, aiPrompt: String, targetType: String, targetId: String, enabled: Boolean): Long {
        ensureChannelScheduleTable()
        return if (id > 0) {
            stmt("UPDATE channel_schedules SET channel_id=?, name=?, cron=?, content=?, ai_prompt=?, target_type=?, target_id=?, enabled=? WHERE id=?", channelId, name, cron, content, aiPrompt, targetType, targetId, if (enabled) 1 else 0, id)
            id
        } else {
            stmt("INSERT INTO channel_schedules (channel_id,name,cron,content,ai_prompt,target_type,target_id,enabled,last_run,created_at) VALUES (?,?,?,?,?,?,?,?,?,?)", channelId, name, cron, content, aiPrompt, targetType, targetId, if (enabled) 1 else 0, 0L, System.currentTimeMillis())
            lastInsertId()
        }
    }

    fun deleteChannelSchedule(id: Long) { ensureChannelScheduleTable(); stmt("DELETE FROM channel_schedules WHERE id=?", id) }

    fun markChannelScheduleRun(id: Long, ts: Long) { ensureChannelScheduleTable(); stmt("UPDATE channel_schedules SET last_run=? WHERE id=?", ts, id) }

    fun ensureChannelLogTable() {
        runCatching { stmt("CREATE TABLE IF NOT EXISTS channel_logs (id INTEGER PRIMARY KEY AUTOINCREMENT, channel_id INTEGER NOT NULL, direction TEXT NOT NULL, text TEXT NOT NULL, ok INTEGER NOT NULL DEFAULT 1, detail TEXT NOT NULL DEFAULT '', created_at INTEGER NOT NULL)") }
    }

    fun addChannelLog(channelId: Long, direction: String, text: String, ok: Boolean, detail: String = "") {
        ensureChannelLogTable()
        runCatching { stmt("INSERT INTO channel_logs (channel_id,direction,text,ok,detail,created_at) VALUES (?,?,?,?,?,?)", channelId, direction, text.take(1000), if (ok) 1 else 0, detail.take(500), System.currentTimeMillis()) }
        runCatching { stmt("DELETE FROM channel_logs WHERE id NOT IN (SELECT id FROM channel_logs ORDER BY id DESC LIMIT 2000)") }
    }

    fun getChannelLogs(channelId: Long, limit: Int = 50): List<Map<String, Any?>> = runCatching {
        ensureChannelLogTable()
        query("SELECT * FROM channel_logs WHERE channel_id=? ORDER BY id DESC LIMIT ${limit.coerceIn(1, 500)}", channelId).map { r ->
            mapOf(
                "id" to ((r["id"] as Number).toLong()),
                "direction" to (r["direction"] as? String ?: ""),
                "text" to (r["text"] as? String ?: ""),
                "ok" to ((r["ok"] as? Number)?.toInt() == 1),
                "detail" to (r["detail"] as? String ?: ""),
                "createdAt" to ((r["created_at"] as? Number)?.toLong() ?: 0L)
            )
        }
    }.getOrDefault(emptyList())



    fun deleteKbDoc(docId: Long, kbId: Long) {
        stmt("DELETE FROM kb_chunks WHERE doc_id=?", docId)
        stmt("DELETE FROM kb_docs WHERE id=?", docId)
        val ckAll = queryOne("SELECT COUNT(*) FROM kb_chunks WHERE kb_id=?", kbId) ?: 0
        val dc = queryOne("SELECT COUNT(*) FROM kb_docs WHERE kb_id=?", kbId) ?: 0
        stmt("UPDATE kb_bases SET doc_count=?, chunk_count=?, updated_at=? WHERE id=?", dc, ckAll, System.currentTimeMillis(), kbId)
    }

    /** 清空文档（重建用） */
    fun clearKbDocs(kbId: Long) {
        stmt("DELETE FROM kb_chunks WHERE kb_id=?", kbId)
        stmt("DELETE FROM kb_docs WHERE kb_id=?", kbId)
        stmt("UPDATE kb_bases SET doc_count=0, chunk_count=0, updated_at=? WHERE id=?", System.currentTimeMillis(), kbId)
    }

    /** 获取知识库全部分块（检索用；带 docTitle 便于展示出处） */
    fun getKbChunks(kbId: Long, limit: Int = 2000): List<Map<String, Any?>> =
        query("SELECT c.*, d.title AS doc_title FROM kb_chunks c LEFT JOIN kb_docs d ON c.doc_id=d.id WHERE c.kb_id=? ORDER BY c.chunk_index LIMIT $limit", kbId).map { row ->
            mapOf(
                "id" to (row["id"] as Number).toLong(),
                "kbId" to kbId,
                "docId" to ((row["doc_id"] as? Number)?.toLong() ?: 0L),
                "chunkIndex" to ((row["chunk_index"] as? Number)?.toInt() ?: 0),
                "content" to (row["content"] as? String ?: ""),
                "tokens" to ((row["tokens"] as? Number)?.toInt() ?: 0),
                "docTitle" to (row["doc_title"] as? String ?: "")
            )
        }

    /** ★ v1.245 读取某知识库已缓存的向量（chunkIndex → 向量） */
    fun getKbVectors(kbId: Long, model: String): MutableMap<Long, DoubleArray> {
        val out = HashMap<Long, DoubleArray>()
        query("SELECT chunk_id, vec FROM kb_vec WHERE kb_id=? AND model=?", kbId, model).forEach { row ->
            val idx = (row["chunk_id"] as? Number)?.toLong() ?: return@forEach
            val parts = (row["vec"] as? String ?: "").split(',')
            if (parts.size > 1) {
                val arr = parts.mapNotNull { it.toDoubleOrNull() }.toDoubleArray()
                if (arr.isNotEmpty()) out[idx] = arr
            }
        }
        return out
    }

    /** ★ v1.245 保存向量缓存（覆盖写） */
    fun saveKbVectors(kbId: Long, model: String, vectors: Map<Long, DoubleArray>) {
        val now = System.currentTimeMillis()
        vectors.forEach { (cid, v) ->
            runCatching {
                stmt("INSERT OR REPLACE INTO kb_vec (kb_id,chunk_id,model,dim,vec,created_at) VALUES (?,?,?,?,?,?)",
                    kbId, cid, model, v.size, v.joinToString(","), now)
            }
        }
    }

    /** ★ v1.245 清理知识库向量缓存（文档变更/删除时调用） */
    fun clearKbVectors(kbId: Long) {
        runCatching { stmt("DELETE FROM kb_vec WHERE kb_id=?", kbId) }
    }

    /** 跨库检索（沙盒 kb_search 支持多个 kb 逗号分隔） */
    fun searchKbAcross(kbIds: List<Long>, query: String, topKPerKb: Int = 3): List<Map<String, Any?>> {
        if (kbIds.isEmpty()) return emptyList()
        val results = mutableListOf<Map<String, Any?>>()
        for (kid in kbIds) {
            runCatching {
                val r = com.qitong.gateway.kb.KBEngine.search(this, kid, query, topKPerKb)
                val kbName = getKbBaseById(kid)?.get("name") as? String ?: "库$kid"
                r.forEach { res ->
                    results.add(mapOf(
                        "kbId" to kid,
                        "kbName" to kbName,
                        "content" to (res["content"] as? String ?: ""),
                        "docTitle" to (res["docTitle"] as? String ?: ""),
                        "score" to (res["score"] as? Double ?: 0.0)
                    ))
                }
            }
        }
        return results.sortedByDescending { it["score"] as? Double ?: 0.0 }
    }

    // ============ ★ v1.195 多子 Agent 任务（subagent_tasks） ============

    /** 新增子任务（返回任务ID） */
    fun addSubagentTask(parentUserId: Long, parentChannel: String, parentSession: String, agentName: String, taskDesc: String, model: String = "qtai-sj"): Long {
        stmt(
            "INSERT INTO subagent_tasks (parent_user_id,parent_channel,parent_session,agent_name,task_desc,model,status,created_at) VALUES (?,?,?,?,?,?,?,?)",
            parentUserId, parentChannel, parentSession, agentName, taskDesc, model, "running", System.currentTimeMillis()
        )
        return lastInsertId()
    }

    /** 完成子任务（成功/失败） */
    fun finishSubagentTask(id: Long, success: Boolean, result: String = "", error: String = "") {
        stmt(
            "UPDATE subagent_tasks SET status=?, result=?, error=?, finished_at=? WHERE id=?",
            if (success) "done" else "failed", result, error, System.currentTimeMillis(), id
        )
    }

    /** 查子任务（按父用户/状态过滤） */
    fun getSubagentTasks(parentUserId: Long = 0L, status: String? = null, limit: Int = 20): List<Map<String, Any?>> {
        val conds = mutableListOf<String>()
        val args = mutableListOf<Any>()
        if (parentUserId > 0) { conds.add("parent_user_id=?"); args.add(parentUserId) }
        if (status != null) { conds.add("status=?"); args.add(status) }
        val where = if (conds.isEmpty()) "" else " WHERE " + conds.joinToString(" AND ")
        val rows = query("SELECT * FROM subagent_tasks$where ORDER BY id DESC LIMIT $limit", *args.toTypedArray())
        return rows.map { row ->
            mapOf(
                "id" to ((row["id"] as Number).toLong()),
                "parentUserId" to ((row["parent_user_id"] as? Number)?.toLong() ?: 0L),
                "parentChannel" to (row["parent_channel"] as? String ?: ""),
                "parentSession" to (row["parent_session"] as? String ?: ""),
                "agentName" to (row["agent_name"] as? String ?: "subagent"),
                "taskDesc" to (row["task_desc"] as? String ?: ""),
                "model" to (row["model"] as? String ?: "qtai-sj"),
                "status" to (row["status"] as? String ?: "running"),
                "result" to (row["result"] as? String ?: ""),
                "error" to (row["error"] as? String ?: ""),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0L),
                "finishedAt" to ((row["finished_at"] as? Number)?.toLong() ?: 0L)
            )
        }
    }

    /** 查单个子任务 */
    fun getSubagentTaskById(id: Long): Map<String, Any?>? =
        query("SELECT * FROM subagent_tasks WHERE id=?", id).firstOrNull()?.let { row ->
            mapOf(
                "id" to ((row["id"] as Number).toLong()),
                "parentUserId" to ((row["parent_user_id"] as? Number)?.toLong() ?: 0L),
                "parentChannel" to (row["parent_channel"] as? String ?: ""),
                "parentSession" to (row["parent_session"] as? String ?: ""),
                "agentName" to (row["agent_name"] as? String ?: "subagent"),
                "taskDesc" to (row["task_desc"] as? String ?: ""),
                "model" to (row["model"] as? String ?: "qtai-sj"),
                "status" to (row["status"] as? String ?: "running"),
                "result" to (row["result"] as? String ?: ""),
                "error" to (row["error"] as? String ?: ""),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0L),
                "finishedAt" to ((row["finished_at"] as? Number)?.toLong() ?: 0L)
            )
        }

    /** 删除子任务（清理） */
    fun deleteSubagentTask(id: Long) { stmt("DELETE FROM subagent_tasks WHERE id=?", id) }

    // ============ 大脑记忆（按用户隔离） ============

    /** ★ v1.166 统计用户记忆条数（滚动摘要触发用，不触发 accessCount） */
    fun getMemoriesCount(userId: Long): Int =
        (queryOne("SELECT COUNT(*) FROM brain_memory WHERE user_id=?", userId) as? Number)?.toInt() ?: 0

    /** ★ v1.166 读取最近 N 条记忆内容（滚动摘要用，不触发 accessCount） */
    fun getMemoriesForSummary(userId: Long, limit: Int = 5): List<String> =
        query("SELECT content FROM brain_memory WHERE user_id=? ORDER BY timestamp DESC LIMIT $limit", userId)
            .map { (it["content"] as? String).orEmpty() }
            .filter { it.isNotBlank() }

    /** ★ v1.166 读取用户记忆（注入用）：带日期来源标记，让模型分清「历史」和「当下」
     *  对齐大脑模块建议 1/2：注入格式 【历史记忆·日期】内容；accessCount 命中即 +1 */
    fun getMemories(userId: Long, limit: Int = 100): List<Map<String, Any?>> =
        query("SELECT * FROM brain_memory WHERE user_id=? ORDER BY importance DESC, timestamp DESC LIMIT $limit", userId).map {
            val mid = (it["id"] as Number).toLong()
            // ★ 命中即 +1（建议2：让 accessCount 真正增长，long 层不再做空壳）
            runCatching { stmt("UPDATE brain_memory SET access_count=access_count+1 WHERE id=?", mid) }
            mapOf(
                "id" to mid,
                "title" to (it["title"] as? String ?: ""),
                "content" to (it["content"] as? String ?: ""),
                "type" to (it["type"] as? String ?: "short"),
                "emotion" to (it["emotion"] as? String ?: "neutral"),
                "importance" to ((it["importance"] as? Number)?.toInt() ?: 5),
                "timestamp" to ((it["timestamp"] as? Number)?.toLong() ?: 0),
                "accessCount" to ((it["access_count"] as? Number)?.toInt() ?: 0) + 1,
                "source" to (it["source"] as? String ?: "chat"),
                "tags" to (it["tags"] as? String ?: ""),
                "modelId" to (it["model_id"] as? String ?: "")
            )
        }

    // ★ v1.168 场景隔离：绑定账号的 QQ 记忆按场景 tag 读写（私聊 tags=qq_c2c / 群聊 tags=qq_group:{groupOpenid}）
    fun getMemoriesByTag(userId: Long, tag: String, limit: Int = 8): List<Map<String, Any?>> =
        query("SELECT * FROM brain_memory WHERE user_id=? AND tags=? ORDER BY importance DESC, timestamp DESC LIMIT $limit", userId, tag).map {
            val mid = (it["id"] as Number).toLong()
            runCatching { stmt("UPDATE brain_memory SET access_count=access_count+1 WHERE id=?", mid) }
            mapOf(
                "id" to mid,
                "title" to (it["title"] as? String ?: ""),
                "content" to (it["content"] as? String ?: ""),
                "type" to (it["type"] as? String ?: "short"),
                "emotion" to (it["emotion"] as? String ?: "neutral"),
                "importance" to ((it["importance"] as? Number)?.toInt() ?: 5),
                "timestamp" to ((it["timestamp"] as? Number)?.toLong() ?: 0),
                "accessCount" to ((it["access_count"] as? Number)?.toInt() ?: 0) + 1,
                "source" to (it["source"] as? String ?: "chat"),
                "tags" to (it["tags"] as? String ?: ""),
                "modelId" to (it["model_id"] as? String ?: "")
            )
        }
    fun getMemorySummariesByTag(userId: Long, tag: String, limit: Int = 3): List<Map<String, Any?>> =
        query("SELECT * FROM memory_summary WHERE user_id=? AND tags=? ORDER BY created_at DESC LIMIT $limit", userId, tag).map {
            mapOf(
                "id" to ((it["id"] as Number).toLong()),
                "content" to (it["content"] as? String ?: ""),
                "tags" to (it["tags"] as? String ?: ""),
                "createdAt" to ((it["created_at"] as? Number)?.toLong() ?: 0)
            )
        }
    /** ★ v1.166 记忆淘汰：importance 优先 + 时间兜底（不再纯 takeLast 砍高分）
     *  对齐大脑模块建议 6：重要性评分真正参与淘汰，importance>=7 的记忆不会被普通对话挤掉 */
    fun trimMemories(userId: Long, max: Int) {
        val total = queryOne("SELECT COUNT(*) FROM brain_memory WHERE user_id=?", userId)?.toInt() ?: 0
        if (total <= max) return
        // 高分保护段：importance>=7 全保留；剩余名额按时间最新保留
        val high = query("SELECT id FROM brain_memory WHERE user_id=? AND importance>=7 ORDER BY timestamp DESC", userId)
        val keepIds = high.map { (it["id"] as Number).toLong() }.toMutableList()
        val remain = max - keepIds.size
        if (remain > 0) {
            val rest = query("SELECT id FROM brain_memory WHERE user_id=? AND importance<7 ORDER BY timestamp DESC LIMIT $remain", userId)
            keepIds.addAll(rest.map { (it["id"] as Number).toLong() })
        }
        // 删除不在保留名单的
        if (keepIds.isEmpty()) {
            stmt("DELETE FROM brain_memory WHERE user_id=?", userId)
        } else {
            val placeholders = keepIds.joinToString(",") { "?" }
            stmt("DELETE FROM brain_memory WHERE user_id=? AND id NOT IN ($placeholders)", userId, *keepIds.toTypedArray())
        }
    }

    /** ★ v1.166 滚动摘要表：每 N 轮把对话压成结构化摘要（token 降一个数量级，对齐大脑模块建议 3） */
    fun addMemorySummary(userId: Long, content: String, tags: String = ""): Long {
        val now = System.currentTimeMillis()
        stmt(
            "INSERT INTO memory_summary (user_id,content,tags,created_at) VALUES (?,?,?,?)",
            userId, content.take(800), tags, now
        )
        // 每用户只保留最近 8 条摘要
        val total = queryOne("SELECT COUNT(*) FROM memory_summary WHERE user_id=?", userId)?.toInt() ?: 0
        if (total > 8) {
            val oldIds = query("SELECT id FROM memory_summary WHERE user_id=? ORDER BY created_at DESC LIMIT $total", userId)
                .map { (it["id"] as Number).toLong() }
            oldIds.takeLast(total - 8).forEach { stmt("DELETE FROM memory_summary WHERE id=?", it) }
        }
        return lastInsertId()
    }

    /** ★ v1.166 读取最近 N 条滚动摘要（注入用，比原文堆叠省 token） */
    fun getMemorySummaries(userId: Long, limit: Int = 3): List<Map<String, Any?>> =
        query("SELECT * FROM memory_summary WHERE user_id=? ORDER BY created_at DESC LIMIT $limit", userId).map {
            mapOf(
                "id" to ((it["id"] as Number).toLong()),
                "content" to (it["content"] as? String ?: ""),
                "tags" to (it["tags"] as? String ?: ""),
                "createdAt" to ((it["created_at"] as? Number)?.toLong() ?: 0)
            )
        }

    /** ★ v1.166 记忆重要性弱规则：关键词命中 +1（基线 5，不超过 9，避免「记住很重要」就永久霸位） */
    fun calcImportance(content: String, base: Int = 5): Int {
        val keywords = listOf("很重要", "记住", "务必", "关键", "密码", "账号", " deadline", "截止", "提醒", "别忘")
        val hit = keywords.count { content.contains(it, true) }
        return (base + hit).coerceAtMost(9)
    }

    // ============ ★ v1.177 记忆智能化：个人信息识别 + 主动回忆 ============

    /**
     * 识别消息是否为「高价值个人信息」（名字/职业/喜好/习惯/家庭/身份/联系方式等）。
     * 命中则返回该信息的类型标签（如 name/job/hobby/habit/family/contact/agree），否则返回 null。
     * 规则驱动（够用且不依赖模型），命中信息存为 type=long 长期记忆、importance 高。
     */
    fun classifyPersonalInfo(content: String): String? {
        val c = content.trim()
        if (c.length < 2 || c.length > 80) return null   // 太短/太长不算
        // 名字：我叫/我是/你可以叫我/叫我（不含"我是谁"这类疑问）
        if (Regex("""(我叫|我的名字是|你可以叫我|叫我|别人叫我|朋友叫我)[\s:：]?[\u4e00-\u9fa5A-Za-z]{1,12}""").containsMatchIn(c) && !c.contains("?")) return "name"
        // 自我介绍句式：我是[职业/身份]（我是学生/我是程序员/我是老师）
        if (Regex("""我是(一名|一个|个)?[\u4e00-\u9fa5A-Za-z]{1,10}(生|师|员|工|医生|护士|工程师|程序员|设计师|学生|老师|老板|宝妈)?$""").containsMatchIn(c)) return "identity"
        // 职业：做...工作 / 在...上班 / 干...
        if (Regex("""(做|干|从事|负责|现在的职业是)[\s:：]?[\u4e00-\u9fa5A-Za-z]{1,14}(工作|行业|职业)?""").containsMatchIn(c) || c.contains("上班") || c.contains("的职业是")) return "job"
        // 喜好：我喜欢/爱/最爱/喜欢[xx] / 不太喜欢
        if (Regex("""(我喜欢|我爱|我超喜欢|最爱|我最爱|特别喜欢|超爱)[\s:：]?[\u4e00-\u9fa5A-Za-z0-9]{1,16}""").containsMatchIn(c) || c.contains("我喜欢")) return "hobby"
        // 习惯/日常：我习惯/我一般/我每天/我经常/我通常
        if (Regex("""(我习惯|我一般|我每天|我经常|我通常|我平时|我总爱)[\s:：]?[\u4e00-\u9fa5A-Za-z0-9]{1,20}""").containsMatchIn(c)) return "habit"
        // 家庭/情感：我家人/我爸妈/我孩子/我对象/我老公/我老婆/我家
        if (Regex("""(我家人|我爸爸|我妈妈|我爸妈|我孩子|我儿子|我女儿|我对象|我老公|我老婆|我男|我女|我家里|我家)""").containsMatchIn(c)) return "family"
        // 联系方式/账号：我QQ/我微信/我电话/我邮箱
        if (Regex("""(我QQ|我的QQ|我微信|我的微信|我电话|我的电话|我邮箱|我的邮箱|我手机|我的手机)""").containsMatchIn(c)) return "contact"
        // 重要约定：答应/说好/约定/一起（含"下次/明天/到时候"）
        if (Regex("""(说好了|答应你|约定|下次一定|说好|一言为定|改天|有空一起)""").containsMatchIn(c)) return "agree"
        return null
    }

    /**
     * ★ 主动回忆：按回顾关键词命中记忆，返回格式化的「回忆注入」文本。
     * 触发词：上次/之前/以前/我记得/还记得/你叫什么/我叫什么/我们说好/约定。
     * 只返回 importance 高 + 最近访问的记忆，控制条数防刷屏。
     */
    fun recallMemories(userId: Long, message: String, limit: Int = 3): String {
        if (userId <= 0) return ""
        val triggers = listOf("上次", "之前", "以前", "我还记得", "你记得", "还记得", "说好", "约定", "我们说", "我叫什么", "你叫什么")
        if (!triggers.any { message.contains(it, true) }) return ""
        // 从消息里提取可能的回忆关键词（去掉停用词后取实词片段，最多取 2 个）
        val words = message.replace(Regex("[，。！？、,.!?\\s：:]+"), " ")
            .split(" ")
            .map { it.trim() }
            .filter { it.length >= 2 && !triggers.contains(it) }
            .take(2)
        // 构造查询：base 条件（高价值记忆） + 每个关键词 AND (content LIKE ? OR title LIKE ?)
        val cond = StringBuilder("user_id=? AND (type='long' OR importance>=6)")
        val args = mutableListOf<Any>(userId)
        for (w in words) {
            cond.append(" AND (content LIKE ? OR title LIKE ?)")
            args.add("%$w%")
            args.add("%$w%")
        }
        val rows = try {
            query(
                "SELECT content FROM brain_memory WHERE $cond ORDER BY importance DESC, access_count DESC, timestamp DESC LIMIT $limit",
                *args.toTypedArray()
            )
        } catch (_: Exception) { emptyList() }
        if (rows.isEmpty()) return ""
        return rows.map { "【回忆】${(it["content"] as? String ?: "").take(60)}" }.joinToString("\n")
    }

    /** 按 ID 批量取记忆内容（主动回忆命中后组装注入用） */
    fun getMemoriesByIds(ids: List<Long>): List<Map<String, Any?>> {
        if (ids.isEmpty()) return emptyList()
        val idsStr = ids.joinToString(",")
        return try {
            query("SELECT * FROM brain_memory WHERE id IN ($idsStr)").map {
                mapOf(
                    "id" to ((it["id"] as Number).toLong()),
                    "title" to (it["title"] as? String ?: ""),
                    "content" to (it["content"] as? String ?: ""),
                    "type" to (it["type"] as? String ?: "short"),
                    "importance" to ((it["importance"] as? Number)?.toInt() ?: 5)
                )
            }
        } catch (_: Exception) { emptyList() }
    }

    /** ★ v1.166 获取全部记忆（管理员用）：含账号记忆 + QQ/微信/群 来源记忆，备注来源标签
     *  ★ v1.161 记忆隔离升级：管理员默认只返回自己的账号记忆；传 userId 查指定账号、传 openid/botId 查指定渠道用户 */
    fun getAllMemories(
        limit: Int = 500,
        userId: Long = 0L,
        openid: String = "",
        botId: Long = 0L
    ): List<Map<String, Any?>> {
        val where = StringBuilder("1=1")
        val args = mutableListOf<Any>()
        if (userId > 0) { where.append(" AND user_id=?"); args.add(userId) }
        if (openid.isNotBlank()) {
            // 微信记忆 tags=wx:{openid} 或 wx:{botId}:{openid}；QQ记忆 tags=qq:{openid}
            where.append(" AND (tags=? OR tags=? OR tags=?)")
            args.add("qq:$openid"); args.add("wx:$openid"); args.add("wx:$botId:$openid")
        }
        if (botId > 0) {
            where.append(" AND tags LIKE ?")
            args.add("wx:$botId:%")
        }
        val sql = "SELECT * FROM brain_memory WHERE $where ORDER BY importance DESC, timestamp DESC LIMIT $limit"
        return query(sql, *args.toTypedArray()).map { it ->
            val tags = (it["tags"] as? String ?: "")
            // 解析来源备注：qq:openid → QQ用户openid；wx:openid/wx:botId:openid → 微信用户openid；group:xxx → 群xxx；空 → 账号记忆
            val sourceNote = when {
                tags.startsWith("qq:") -> "QQ用户 ${tags.removePrefix("qq:")}"
                tags.startsWith("wx:") -> {
                    val wxId = tags.removePrefix("wx:")
                    if (wxId.contains(":")) "微信用户 ${wxId.substringAfter(":")}（bot#${wxId.substringBefore(":")}）" else "微信用户 $wxId"
                }
                tags.startsWith("group:") -> "QQ群 ${tags.removePrefix("group:")}"
                else -> "账号记忆"
            }
            mapOf(
                "id" to ((it["id"] as Number).toLong()),
                "title" to (it["title"] as? String ?: ""),
                "content" to (it["content"] as? String ?: ""),
                "type" to (it["type"] as? String ?: "short"),
                "emotion" to (it["emotion"] as? String ?: "neutral"),
                "importance" to ((it["importance"] as? Number)?.toInt() ?: 5),
                "timestamp" to ((it["timestamp"] as? Number)?.toLong() ?: 0),
                "accessCount" to ((it["access_count"] as? Number)?.toInt() ?: 0),
                "source" to (it["source"] as? String ?: "chat"),
                "tags" to tags,
                "modelId" to (it["model_id"] as? String ?: ""),
                "sourceNote" to sourceNote
            )
        }
    }

    /** v47 记忆命中计数：记忆被使用时 access_count+1，返回新计数 */
    fun bumpMemoryAccess(id: Long): Int {
        stmt("UPDATE brain_memory SET access_count=access_count+1 WHERE id=?", id)
        return queryOne("SELECT access_count FROM brain_memory WHERE id=?", id)?.toInt() ?: 0
    }

    /** v47 高频记忆提升：access_count>=5 的记忆（可注入系统提示词） */
    fun getPromotedMemories(userId: Long, minHits: Int = 5, limit: Int = 10): List<String> =
        query("SELECT content FROM brain_memory WHERE user_id=? AND access_count>=? ORDER BY access_count DESC, importance DESC LIMIT $limit", userId, minHits)
            .map { (it["content"] as? String).orEmpty() }
            .filter { it.isNotBlank() }
    fun addMemory(userId: Long, title: String, content: String, type: String, emotion: String, importance: Int, source: String, tags: String, modelId: String): Long {
        val now = System.currentTimeMillis()
        stmt(
            "INSERT INTO brain_memory (user_id,title,content,type,emotion,importance,timestamp,source,tags,model_id) VALUES (?,?,?,?,?,?,?,?,?,?)",
            userId, title, content, type, emotion, importance, now, source, tags, modelId
        )
        val id = lastInsertId()
        // ★ v1.183 记忆沉淀事件发布：三渠道（内置聊天/QQ/微信）统一在此发布 MEMORY_SAVED 事件
        //   订阅者可联动首页系统动态/审计统计/用户画像，事件总线由 v1.178 管道装配挂载，无订阅者零开销
        if (importance >= 5) {
            try {
                com.qitong.gateway.pipeline.GatewayEventBus.publish(
                    com.qitong.gateway.pipeline.GatewayEventBus.Events.MEMORY_SAVED,
                    mapOf(
                        "userId" to userId, "title" to title, "content" to content.take(120),
                        "type" to type, "importance" to importance, "source" to source
                    )
                )
            } catch (_: Exception) { /* 事件发布失败不影响记忆落库 */ }
        }
        return id
    }

    // ============ 响应缓存（v92：同请求短时间命中直接返回，省 token 省延迟） ============

    fun getResponseCache(cacheKey: String, maxAgeMs: Long = 5 * 60 * 1000L): String? {
        // queryOne 只返回 Long，这里用 query 取字符串
        val rows = query("SELECT response_body FROM response_cache WHERE cache_key=? AND created_at>?", cacheKey, System.currentTimeMillis() - maxAgeMs)
        val body = rows.firstOrNull()?.get("response_body") as? String
        if (body.isNullOrBlank()) return null
        // 命中则计数 +1（异步忽略失败）
        runCatching { stmt("UPDATE response_cache SET hit_count=hit_count+1 WHERE cache_key=?", cacheKey) }
        return body
    }

    fun putResponseCache(cacheKey: String, responseBody: String) {
        stmt(
            "INSERT INTO response_cache (cache_key,response_body,created_at,hit_count) VALUES (?,?,?,0) ON CONFLICT(cache_key) DO UPDATE SET response_body=excluded.response_body, created_at=excluded.created_at",
            cacheKey, responseBody, System.currentTimeMillis()
        )
    }

    fun clearResponseCache() {
        stmt("DELETE FROM response_cache")
    }

    /** ★ v92 缓存统计（沙盒 cache_stats 用） */
    fun getResponseCacheStats(): Pair<Long, Long> {
        val total = queryOne("SELECT COUNT(*) FROM response_cache") ?: 0
        val hits = queryOne("SELECT COALESCE(SUM(hit_count),0) FROM response_cache") ?: 0
        return total to hits
    }

    fun deleteMemory(id: Long, userId: Long) {
        stmt("DELETE FROM brain_memory WHERE id=? AND user_id=?", id, userId)
    }

    fun clearMemories(userId: Long) {
        stmt("DELETE FROM brain_memory WHERE user_id=?", userId)
    }

    /** ★ v1.166 管理员删除任意来源记忆（含QQ/微信/群标签记忆） */
    fun deleteMemoryAny(id: Long): Boolean {
        val exists = queryOne("SELECT id FROM brain_memory WHERE id=?", id) != null
        if (exists) stmt("DELETE FROM brain_memory WHERE id=?", id)
        return exists
    }

    /** ★ v1.166 管理员清空全部记忆（含账号/QQ/微信/群来源） */
    fun clearAllMemories(): Int {
        val n = queryOne("SELECT COUNT(*) FROM brain_memory")?.toInt() ?: 0
        stmt("DELETE FROM brain_memory")
        return n
    }

    // ============ ★ v1.166 模型自定义价格表（管理员可维护；计费优先读此表，回退内置 PricingTable） ============

    /** 全部自定义价格（model_id → input/output/updatedAt） */
    fun getAllModelPrices(): List<Map<String, Any?>> =
        query("SELECT * FROM model_prices ORDER BY model_id").map { it ->
            mapOf(
                "modelId" to (it["model_id"] as? String ?: ""),
                "inputPrice" to ((it["input_price"] as? Number)?.toDouble() ?: 0.0),
                "outputPrice" to ((it["output_price"] as? Number)?.toDouble() ?: 0.0),
                "updatedAt" to ((it["updated_at"] as? Number)?.toLong() ?: 0L)
            )
        }

    /** 查某模型自定义输入价（未收录返回 null → 回退内置 PricingTable） */
    fun getModelPrice(modelId: String): Map<String, Any?>? =
        query("SELECT * FROM model_prices WHERE model_id=?", modelId).firstOrNull()?.let { it ->
            mapOf(
                "modelId" to (it["model_id"] as? String ?: ""),
                "inputPrice" to ((it["input_price"] as? Number)?.toDouble() ?: 0.0),
                "outputPrice" to ((it["output_price"] as? Number)?.toDouble() ?: 0.0)
            )
        }

    /** 保存/新增模型价格（upsert） */
    fun saveModelPrice(modelId: String, inputPrice: Double, outputPrice: Double) {
        val now = System.currentTimeMillis()
        val exists = queryOne("SELECT model_id FROM model_prices WHERE model_id=?", modelId) != null
        if (exists) {
            stmt("UPDATE model_prices SET input_price=?, output_price=?, updated_at=? WHERE model_id=?",
                inputPrice, outputPrice, now, modelId)
        } else {
            stmt("INSERT INTO model_prices (model_id,input_price,output_price,updated_at) VALUES (?,?,?,?)",
                modelId, inputPrice, outputPrice, now)
        }
    }

    /** 删除模型价格（返回是否存在） */
    fun deleteModelPrice(modelId: String): Boolean {
        val exists = queryOne("SELECT model_id FROM model_prices WHERE model_id=?", modelId) != null
        if (exists) stmt("DELETE FROM model_prices WHERE model_id=?", modelId)
        return exists
    }

    /** 清空全部自定义价格（管理员） */
    // ============ ★ v1.166 模型映射（alias -> targets 有序列表） ============
    // ★ v1.170 owner_id 隔离：ownerId=0 查全局（管理员）；>0 查全局+自己的
    fun getModelMappings(ownerId: Long = 0L): List<Map<String, Any?>> {
        val rows = if (ownerId > 0)
            query("SELECT * FROM model_mappings WHERE owner_id=0 OR owner_id=? ORDER BY updated_at DESC", ownerId)
        else
            query("SELECT * FROM model_mappings ORDER BY updated_at DESC")
        return rows.map { row ->
            mapOf(
                "alias" to (row["alias"] as? String ?: ""),
                "targets" to (row["targets"] as? String ?: ""),
                "enabled" to ((row["enabled"] as? Number)?.toInt() == 1),
                "ownerId" to ((row["owner_id"] as? Number)?.toLong() ?: 0L),
                "updatedAt" to ((row["updated_at"] as? Number)?.toLong() ?: 0)
            )
        }
    }
    fun getModelMapping(alias: String): Map<String, Any?>? {
        val rows = query("SELECT * FROM model_mappings WHERE alias=?", alias)
        val row = rows.firstOrNull() ?: return null
        return mapOf(
            "alias" to (row["alias"] as? String ?: ""),
            "targets" to (row["targets"] as? String ?: ""),
            "enabled" to ((row["enabled"] as? Number)?.toInt() == 1),
            "ownerId" to ((row["owner_id"] as? Number)?.toLong() ?: 0L),
            "updatedAt" to ((row["updated_at"] as? Number)?.toLong() ?: 0)
        )
    }
    fun saveModelMapping(alias: String, targets: String, enabled: Boolean, ownerId: Long = 0L) {
        // ★ v1.170 冲突处理：同一 alias 若已被他人（owner 不同）占用 → 拒绝覆盖；自己的或全局的允许更新
        val existRow = query("SELECT owner_id FROM model_mappings WHERE alias=?", alias).firstOrNull()
        val exist = existRow?.let { (it["owner_id"] as? Number)?.toLong() ?: 0L }
        if (exist != null && exist != ownerId) { return }  // 撞名：静默失败（调用侧可提示）
        stmt(
            "INSERT INTO model_mappings (alias,targets,enabled,owner_id,updated_at) VALUES (?,?,?,?,?) ON CONFLICT(alias) DO UPDATE SET targets=?, enabled=?, owner_id=?, updated_at=?",
            alias, targets, if (enabled) 1 else 0, ownerId, System.currentTimeMillis(), targets, if (enabled) 1 else 0, ownerId, System.currentTimeMillis()
        )
    }
    fun deleteModelMapping(alias: String, ownerId: Long = 0L): Boolean {
        val existRow = query("SELECT owner_id FROM model_mappings WHERE alias=?", alias).firstOrNull()
        if (existRow == null) return false
        val existOwner = (existRow["owner_id"] as? Number)?.toLong() ?: 0L
        // ★ v1.170 归属保护：仅属主或管理员(ownerId=0 标记)可删；他人别名不可删
        if (existOwner != ownerId && ownerId != 0L) return false
        stmt("DELETE FROM model_mappings WHERE alias=?", alias)
        return true
    }
    fun clearModelMappings(ownerId: Long = 0L): Int {
        val n = if (ownerId > 0)
            queryOne("SELECT COUNT(*) FROM model_mappings WHERE owner_id=?", ownerId)?.toInt() ?: 0
        else
            queryOne("SELECT COUNT(*) FROM model_mappings")?.toInt() ?: 0
        if (ownerId > 0) stmt("DELETE FROM model_mappings WHERE owner_id=?", ownerId) else stmt("DELETE FROM model_mappings")
        return n
    }

    // ============ ★ v1.166 表达式计费规则 ============
    fun getPricingRules(): List<Map<String, Any?>> =
        query("SELECT * FROM pricing_rules ORDER BY updated_at DESC").map { row ->
            mapOf(
                "id" to ((row["id"] as Number).toLong()),
                "name" to (row["name"] as? String ?: ""),
                "modelPattern" to (row["model_pattern"] as? String ?: ""),
                "role" to (row["role"] as? String ?: ""),
                "timeRange" to (row["time_range"] as? String ?: ""),
                "price" to ((row["price"] as? Number)?.toDouble() ?: -1.0),
                "multiplier" to ((row["multiplier"] as? Number)?.toDouble() ?: 1.0),
                "enabled" to (((row["enabled"] as? Number)?.toInt() ?: 1) == 1),
                "updatedAt" to ((row["updated_at"] as? Number)?.toLong() ?: 0)
            )
        }
    fun savePricingRule(id: Long, name: String, modelPattern: String, role: String, timeRange: String, price: Double, multiplier: Double, enabled: Boolean) {
        if (id > 0) stmt(
            "UPDATE pricing_rules SET name=?,model_pattern=?,role=?,time_range=?,price=?,multiplier=?,enabled=?,updated_at=? WHERE id=?",
            name, modelPattern, role, timeRange, price, multiplier, if (enabled) 1 else 0, System.currentTimeMillis(), id
        )
        else stmt(
            "INSERT INTO pricing_rules (name,model_pattern,role,time_range,price,multiplier,enabled,updated_at) VALUES (?,?,?,?,?,?,?,?)",
            name, modelPattern, role, timeRange, price, multiplier, if (enabled) 1 else 0, System.currentTimeMillis()
        )
    }
    fun deletePricingRule(id: Long) { stmt("DELETE FROM pricing_rules WHERE id=?", id) }
    fun clearPricingRules(): Int {
        val n = queryOne("SELECT COUNT(*) FROM pricing_rules")?.toInt() ?: 0
        stmt("DELETE FROM pricing_rules")
        return n
    }

    // ============ ★ v1.166 渠道分组 ============
    fun getChannelGroups(): List<Map<String, Any?>> =
        query("SELECT * FROM channel_groups ORDER BY updated_at DESC").map { row ->
            mapOf(
                "name" to (row["name"] as? String ?: ""),
                "description" to (row["description"] as? String ?: ""),
                "updatedAt" to ((row["updated_at"] as? Number)?.toLong() ?: 0)
            )
        }
    fun saveChannelGroup(name: String, description: String) {
        stmt(
            "INSERT INTO channel_groups (name,description,updated_at) VALUES (?,?,?) ON CONFLICT(name) DO UPDATE SET description=?, updated_at=?",
            name, description, System.currentTimeMillis(), description, System.currentTimeMillis()
        )
    }
    fun deleteChannelGroup(name: String) {
        stmt("DELETE FROM channel_groups WHERE name=?", name)
        // 同步清掉该组下模型的 group
        stmt("UPDATE models SET channel_group='' WHERE channel_group=?", name)
    }

    fun clearAllModelPrices(): Int {
        val n = queryOne("SELECT COUNT(*) FROM model_prices")?.toInt() ?: 0
        stmt("DELETE FROM model_prices")
        return n
    }

    // ============ 计划任务（v76：AI 安排未来执行任务；v84：CronExpression 周期任务） ============

    fun addScheduledTask(channel: String, userOpenid: String, taskType: String, content: String, runAt: Long, cronExpr: String = "", intervalMinutes: Int = 0): Long {
        stmt(
            "INSERT INTO scheduled_tasks (channel,user_openid,task_type,content,run_at,status,created_at,cron_expr,interval_minutes) VALUES (?,?,?,?,?,?,?,?,?)",
            channel, userOpenid, taskType, content, runAt, "pending", System.currentTimeMillis(), cronExpr, intervalMinutes
        )
        return lastInsertId()
    }
    fun getScheduledTasks(channel: String? = null, userOpenid: String? = null, status: String? = null, limit: Int = 100): List<Map<String, Any?>> {
        val conds = mutableListOf<String>()
        val args = mutableListOf<Any>()
        if (channel != null) { conds.add("channel=?"); args.add(channel) }
        if (userOpenid != null) { conds.add("user_openid=?"); args.add(userOpenid) }
        if (status != null) { conds.add("status=?"); args.add(status) }
        val where = if (conds.isEmpty()) "" else " WHERE " + conds.joinToString(" AND ")
        return query("SELECT * FROM scheduled_tasks$where ORDER BY run_at ASC LIMIT $limit", *args.toTypedArray()).map {
            mapOf(
                "id" to ((it["id"] as Number).toLong()),
                "channel" to (it["channel"] as? String ?: ""),
                "userOpenid" to (it["user_openid"] as? String ?: ""),
                "taskType" to (it["task_type"] as? String ?: "remind"),
                "content" to (it["content"] as? String ?: ""),
                "runAt" to ((it["run_at"] as? Number)?.toLong() ?: 0),
                "status" to (it["status"] as? String ?: "pending"),
                "createdAt" to ((it["created_at"] as? Number)?.toLong() ?: 0),
                "cronExpr" to (it["cron_expr"] as? String ?: ""),
                "intervalMinutes" to ((it["interval_minutes"] as? Number)?.toInt() ?: 0)
            )
        }
    }

    /** 到期且 pending 的任务（心跳扫描用） */
    fun getDueScheduledTasks(now: Long): List<Map<String, Any?>> =
        getScheduledTasks(status = "pending").filter { (it["runAt"] as? Long ?: 0) <= now }

    // ============ 更新历史（v85：前端/QQ/微信/qtai-sj 可查更新了啥） ============

    /** ★ v1.104 幂等写入：同版本已存在则不重复插入（每次发版启动时同步最新条目到「关于页」） */
    fun addUpdateLog(version: String, title: String, details: String, releasedAt: Long = System.currentTimeMillis()) {
        val exists = queryOne("SELECT COUNT(*) FROM update_logs WHERE version=?", version) ?: 0
        if (exists > 0) {
            // 已存在 → 更新内容（保证与 README 一致）
            stmt("UPDATE update_logs SET title=?, details=?, released_at=? WHERE version=?", title, details, releasedAt, version)
        } else {
            stmt(
                "INSERT INTO update_logs (version,title,details,released_at) VALUES (?,?,?,?)",
                version, title, details, releasedAt
            )
        }
    }

    fun getUpdateLogs(limit: Int = 50): List<Map<String, Any?>> =
        query("SELECT * FROM update_logs ORDER BY released_at DESC LIMIT $limit").map {
            mapOf(
                "id" to ((it["id"] as Number).toLong()),
                "version" to (it["version"] as? String ?: ""),
                "title" to (it["title"] as? String ?: ""),
                "details" to (it["details"] as? String ?: ""),
                "releasedAt" to ((it["released_at"] as? Number)?.toLong() ?: 0)
            )
        }

    /** ★ v1.104 每次启动补齐更新日志（不再只空表播种）：与 README CHANGELOG 保持全量同步，最新在上 */

    // ★ v1.123 多模态迁移：为旧库 models 表补 supports_vision/audio/video 列
    fun migrateMultimodal() {
        runCatching { stmt("ALTER TABLE models ADD COLUMN supports_vision INTEGER NOT NULL DEFAULT 0") }
        runCatching { stmt("ALTER TABLE models ADD COLUMN supports_audio INTEGER NOT NULL DEFAULT 0") }
        runCatching { stmt("ALTER TABLE models ADD COLUMN supports_video INTEGER NOT NULL DEFAULT 0") }
        runCatching { stmt("ALTER TABLE models ADD COLUMN weight INTEGER NOT NULL DEFAULT 50") }
        // ★ v1.285 工具/函数调用通道：为旧库补列
        runCatching { stmt("ALTER TABLE models ADD COLUMN supports_tool INTEGER NOT NULL DEFAULT 0") }
        // ★ v1.173 模型按用户隐藏表（启动即建，防首次访问 no such table）
        runCatching { stmt("CREATE TABLE IF NOT EXISTS model_hidden (user_id INTEGER NOT NULL, model_id INTEGER NOT NULL, created_at INTEGER NOT NULL, PRIMARY KEY (user_id, model_id))") }
        // ★ v1.318.16 一次性数据治理：历史「同步模型」入库时未写归属，产出 39 个 owner_id=0 && is_public=0
        //   的「无主私密」已启用模型 —— 它们对管理员可见、对普通用户的 API Key 完全不可见（/v1/models 少一半）。
        //   这里把它们标为公用（系统模型），让已有模型立刻恢复可见；只执行一次（gateway_config 打标）。
        runCatching {
            if (getConfig("migrate_v131816_sys_models_public", "0") != "1") {
                stmt("UPDATE models SET is_public=1 WHERE owner_id=0 AND is_public=0 AND is_enabled=1")
                setConfig("migrate_v131816_sys_models_public", "1")
            }
        }
    }
    fun seedUpdateLogsIfEmpty() {
  val logs = listOf(
                Triple("v1.318.24", "测速/实测通道整体优化（TTFT/TPS 修正 + 探针并行缓存 + 掩码不再被抹）+ 按源码优化 nginx 反代",
                    "①需求（用户）：模型测速与实测通道目前不好用，全面优化 + 代码整体优化 + 按本源码优化 nginx 反代。②线上实测（改前）：speed_history 24437 行 / 713 model_key，最近一轮 8 个模型全通道失败（智谱 glm-5v-turbo / glm-5.3-flashx / glm-5.4，Agnes image/video/flash 系列），成功模型多为 mask=1 仅文本；nginx 网关站没有关缓冲、没有上游长连接、没有 /api/terminal 专用 SSE location，3 个反代站缺 X-Forwarded-Proto 与 WebSocket Upgrade。③六大根因：a) TPS 虚高——SSE 每个 delta 调 estimateTokens（内部至少算 1 token），短回复被放大数倍；b) 探针串行 + 60s 读超时，单模型 4 个探针最坏 4 分钟；c) 探针无缓存，每轮全量给 700+ 模型打 2800+ 次上游请求，配额打爆后全 429；d) markModelSuccess/Failed 整条重写 ModelHealth 丢掉 channelMask/channelCount，一次真实流量就抹掉实测通道位；e) 单模型测速 addSpeedHistory 没传 channelMask；f) 批量测速整轮一个 try/catch，任一模型抛异常就中断整轮。④修法：TPS 改累积后统一估算；测速 payload 改 temperature=0 / max_tokens=128；测速 client 叠加 callTimeout（8s/30s/33s）防心跳卡死；失败原因人话化（netReason）；新增 ProbeResult + probeModalityEx（200 还要校验非空壳，含 error/空 choices 不算通）+ probeMemo 缓存（配置 speed_probe_ttl_hours 默认 24）+ probeClient 20s 短超时；429 保留上次实测位；markModelSuccess/Failed 继承 channelMask；全量测速与单模型测速结束都 persistMarks(true) 落盘 cap_channel_mask_v1；单模型 4 探针改 coroutineScope + 4×async 并行（最坏 240s→20s）并补传 channelMask、返回 channelFailReasons/textFailReason；批量测速每模型 runCatching 隔离。⑤nginx：ai.jili5.cn 新增 upstream（18889 keepalive 64 / 18080 keepalive 16），/v1 与 /api/terminal 关缓冲/关 gzip/关缓存/600s 超时/200m body，/ 关缓存开 gzip；dsh/qitong/tool.quanxin365.cn 补 X-Forwarded-Proto、WebSocket Upgrade、proxy_http_version 1.1、长超时、关缓冲；改前 .bak-v131824-时间戳，nginx -t 通过后 reload。⑥新增 docs/nginx-反向代理配置模板.md 存档源码对齐模板（含宝塔全局 proxy_cache 坑说明）。"),
                Triple("v1.318.23", "修 /v1/models 对接端口越权泄露：系统共享 key 拿到全部模型（应只 公用+自己的+被授权+系统）",
                    "①需求（用户）：OpenAI 兼容对接端口 /v1/models 把全部模型都显示了，应按当前 key 属主只返回「公用 + 自己的 + 被授权 + 系统」。②线上实测（改前）：遍历线上 34 把启用 key 打 18889/v1/models —— 普通用户 key 6 条（正常）、管理员 key 16 条（正常）、无属主系统共享 key（owner_id=0，如 群友接入-user权限 / 画兔子临时key）16 条全部泄露。③根因：ModelVisibility.canSee 第二条 `if (ownerId <= 0) return true` 原意只给「本地免 key 回环」，但 validateApiKey 对「有效且 owner_id=0 的共享 key」也把 ownerId 置 0 并放行，两种身份撞进同一分支 → 共享 key 被当成无属主=全部可见；转发侧还有两处 `ownerId <= 0 ||` 短路（别名校验 / 通道前缀校验）同样放行。④修法：GatewayProxy.validateApiKey 命中 key 时打标 ApiKeyNoOwnerKey=(entry.ownerId<=0)，把「带共享 key」与「本地免 key」分开；canSee 新增 sharedKey 参数，ownerId<=0 且 sharedKey=true 时改走 canSeeAnon（公用 + 系统模型），与普通用户同口径；/v1/models 与 GatewayProxy 三处（别名反查 / 通道前缀解析 / 转发候选池）全部透传 sharedKey 并删掉无脑短路；/v1/models 的别名条目对共享 key 只列全局映射(owner_id=0)。⑤回退：新增 gateway_config system_key_full_access=true 可即时恢复老行为（默认 false）。本地回环（聊天 SSE / 沙盒 / 心跳 / 智能体）不带 key，行为不变。"),
                Triple("v1.318.22", "修「别人公用的模型不显示」+ 回退 v1.318.21 过度收紧（普通用户也可公用/单独授权）",
                    "①需求（用户）：a) 模型列表里别人公用的模型不显示，只有系统那一个显示；b) v1.318.21 理解错了——普通用户也能共享（单独授权）与公用。②根因（a）：Database.getVisibleModels / getVisibleProviders 的 SQL 只有 `owner_id=0 OR owner_id=?`，根本没把 is_public=1 的别人资源查出来；线上 5 条公用模型里 owner_id=0 的只有 1 条，正好对应「只有一个系统模型显示」，其余 4 条（owner=1 的 glm-5.4 / glm-5.3-flashx / glm-5v-turbo / deepseek-flash）全被 SQL 挡住——上层 ModelVisibility.canSee 虽写了「公用所有人可见」，但拿不到数据等于没生效。③修法（a）：两条 SQL 补 `OR is_public=1`，可见性真正落到数据层。④修法（b）：回退 v1.318.21 的收紧——AdminApi.saveModel / saveProvider 删除「非管理员设公用或新增授权即拒绝」的判定（不再返回 -2），共享字段按提交落库；「只能改自己的资源」仍由 canManageResource 强制。⑤前端：模型弹窗「公用」勾选框与「授权用户」多选恢复对所有人可见；批量设公用不再拦截；服务商弹窗公用勾选框恢复。⑥新增 GET /api/users/brief（任何登录用户可读，只回 id/username/displayName，不含余额额度权限），供普通用户在授权下拉里选人（原 /api/users 普通用户 403 选不到人）。⑦遗留修复：ContextTrimmer 把 4096 当「未声明占位值」（服务商有上限则按上限、否则跳过裁剪，避免长对话被砍到 1600 token）；UpstreamClient 的 HTTPS 代理不再无条件 trust-all，改为 gateway_config proxy_trust_all_certs=true 才放行（默认走系统信任库防中间人）。"),
                Triple("v1.318.21", "模型共享权限收紧：普通用户/代理不能把模型共享给其他用户",
                    "①需求（用户）：普通用户和代理不能把自己的模型单独共享给其他用户。②根因：模型编辑弹窗里的「公用（所有用户可见可用）」勾选框与「授权用户（Ctrl 多选）」下拉对所有人开放，任意用户/代理都能一键把自己的私有模型变成公用或授权给他人；后端 saveModel 也照单全收。③修法（后端硬校验，不可绕过）：AdminApi.saveModel 增加判定——非管理员（role != admin，含 user 与 agent）提交 isPublic=true（且库内原本不是公用）或 authorizedUsers 里出现库内原本没有的新用户 → 直接拒绝（返回 -2），接口层回 403「普通用户/代理不能把模型共享给其他用户（公用与授权仅管理员可设置）」；非管理员提交的 isPublic / authorizedUsers 一律以库内原值为准（不会因提交空值把管理员已设的公用/授权抹掉）。④修法（前端）：模型编辑弹窗按角色隐藏「公用」勾选框与「授权用户」下拉，普通用户只看得到提示「本模型仅你自己可见可用（共享给他人需管理员设置）」；批量操作「批量设公用」非管理员执行即弹提示拦截；提交体缺控件时回填库内原值，避免误清空。⑤管理员不受影响：仍可设公用、可授权任意用户。"),
                Triple("v1.318.20", "修「选了服务商仍报缺少服务商」：前端 api() 字符串 body 未带 Content-Type 导致全站 9 处 POST 静默失败",
                    "①用户反馈：弹窗里所属服务商已选「綦桐合作商1rrx (P2)」、API Key 也填了，点保存仍弹「缺少服务商（请先在弹窗里选择所属服务商）」。②根因（前端，不是服务商）：api() 里 `if(body && typeof body === 'object')` 才序列化并加 Content-Type；而 mkEditKey 等多处调用传的是 `body: JSON.stringify(body)`（字符串），该判断为假 → 请求没有 application/json 头 → 后端 Ktor call.receive<JsonObject>() 反序列化失败 → 各接口 getOrElse 落到空对象 → providerId=0 → 报「缺少服务商」。同一写法共 9 处（多key 添加/编辑 Key、积分池保存、agent-v2 状态与试跑、记忆批量删除等）全部中招。③修法一（前端）：api() 增加分支，body 为字符串时也补 Content-Type: application/json。④修法二（后端兜底）：新增 ApplicationCall.receiveJsonObjectLoose()，先自己读原始字节再 Json.parseToJsonElement，兼容「二次字符串化」的 JSON（带引号的 JSON 字符串自动解包），解析不了才返回空对象且不抛 500；Main.kt 全部 172 处 call.receive<JsonObject>() 统一替换为该函数。⑤验证：普通用户在弹窗里选服务商后保存成功，Key 正常入库。"),
                Triple("v1.318.19", "多key 添加 403/无服务商彻底修好（普通用户也可挂 Key）",
                    "①用户反馈：添加 Key 仍提示无服务商/添加不了；线上日志显示 POST /api/multikey/keys 连续 9 次 403 —— 根因是 v1.318.18 把「可用服务商」按「该用户有可见模型」收紧，普通用户下拉全空，providerId 传 0 或不可用服务商 → 被新加校验拦住。②放宽：/api/multikey/providers 对任意登录用户返回全部启用服务商（管理员返回全部），不再要求模型可见性；saveKey 只保留「服务商必须真实存在」这一条硬校验，删掉模型可见性反射出的 403（key 按 owner_id 归属本人，别人看不到也用不上，放宽不影响隔离）。③前端兜底：点「+ 添加 Key」时若服务商列表尚未加载/为空，先自动拉一次接口再开弹窗，不再停在空下拉；弹窗内默认选中当前下拉值或第一个服务商。④若仍提示无服务商，说明库中没有启用中的服务商，请先到「服务商」页添加。"),
                Triple("v1.318.18", "修「多key 添加提示无服务商」+ 多key 支持普通用户",
                    "①根因（用户反馈：点 + 添加 Key 提示无服务商）：多 key 页的服务商下拉读的是 /api/providers（服务商管理权限可见集），线上 13 个服务商全是某管理员私有，普通用户拿到空数组 → 弹窗没有可选服务商；而且 mkEditKey 里还写了「没在上方选服务商就直接 toast 拦住」，弹窗根本不打开。②修复：去掉硬拦前置判断，弹窗内直接选服务商并默认选中第一个/当前下拉值；新增 GET /api/multikey/providers 接口，按「该用户可用的服务商」（自己是属主 / 公用 / 系统 / 该用户已有可见模型所属服务商 / 已挂过自己 key）返回最小字段（id、名称、customId、类型、是否启用、我的 key 数），绝不回 apiKey/baseUrl/ownerId；服务商为空时页面给出明确引导卡片（找管理员开服务商 或 自己添加）并可一键刷新。③安全兜底：saveKey 增加服务商存在性与「能否挂载」校验，非管理员不能往不可用/已删除的 providerId 灌 key（返回明确中文原因）。④多 key 页对普通用户开放：用户壳导航加「多key」入口并把 multikey 从 DEV_PAGES 移出（数据安全仍由后端 owner 隔离 + API 层保障）。"),
                Triple("v1.318.17", "多 key 独立管理 + 积分池（通用/专属）+ 不放弃重试",
                    "①新增「多key」独立页面（导航位于服务商上方）：先选服务商 → 独立添加/编辑/删除 Key，可设总额度、5h 窗口额度、刷新周期与「免费额度自动更新」（如日日新每周期自动回血）。②权限按归属严格隔离：provider_keys.owner_id 归属本人，列表与写操作只放行 owner 本人与管理员，其他用户看不到也改不了（API Key 一律脱敏不回显）。③积分池体系：新增 quota_pools 表 —— 通用积分池（所有 Free 模型可用）+ 专属池（按模型关键字匹配）；每池含周期额度、活动固定积分、5h 滚动窗口额度与重置时间，页面按「周期刷新 · 本周余额 / 5h 窗口可用 + 百分比进度条 / 下次重置 / 活动固定积分」四宫格可视化。④扣减顺序：Flash-lite 类模型 = 专属池周期 → 通用池周期 → 通用池活动固定；其他模型 = 通用池周期 → 活动固定；每池扣减同受其 5h 窗口额度约束，某池到上限自动暂停转下一池。⑤多 key 优先：候选 key 顺序变为「用户多 key → 系统多 key → 旧密钥池 → 服务商主 key」，额度用完的 key 自动跳过，达到「额度到顶自动切别的线路/模型」。⑥用量记录：新增 quota_usage_log 表，每次成功调用记 tokens 与扣减积分来源，页面「用量记录」页签可查。⑦重试语义改造：同模型超时重试、限流重试默认次数 2 → 10（带指数退避等待，上限 15s），整池一轮全部失败后仍会进入整池重试（默认 3 轮，pool_retry_rounds 可调），只有多轮重试仍无果才返回「所有上游模型均不可用」。"),
                Triple("v1.318.16", "获取模型→手动测速→勾选→添加；修 p数字模型普通 key 看不到", "①服务商「获取模型」流程重做（用户诉求：不要一键全灌）：服务商行新增「获取模型」按钮 → 调 POST /api/providers/{id}/fetch-models 只拉上游 /v1/models 清单不入库 → 弹窗里逐个或「全部测速（仅新模型）」(POST /api/providers/{id}/probe-model，纯探针不写健康缓存不落库) → 快速选择「只选测速通的」→ 「添加勾选的模型」(POST /api/providers/{id}/add-models)。已在库的模型标「已在库」不重复添加，测速通的自动勾上；老「一键同步」按钮保留为兼容入口。②根因修复 /v1/models「p数字 ID 有的不显示」：线上实测同一库管理员看到 57 条、普通用户的 Key 只看到 18 条 —— 39 个已启用模型是 owner_id=0 且 is_public=0 的「无主私密」状态（syncProviderModels 入库时没写归属，AiModel 默认 ownerId=0 / isPublic=false），而 /v1/models 与转发侧固定过滤 isPublic||ownerId==自己||authorized，把它们全部挡掉。③修法：新增 ModelVisibility 统一可见性判定（管理员全见 / 无属主请求全见 / 公用可见 / 私有仅属主与授权人 / **系统模型 owner_id=0 默认对全体用户可见**，可用 gateway_config system_model_visible=false 关掉回退严格口径），替换 8 处各自写死的过滤（/v1/models、主转发模型池、customAlias 反查、通道前缀反查、单模型测速鉴权、测速排行、测速页清单、沙箱 speedtest_rank、配置导出、AI 对话可见模型）；同步/批量添加新模型一律继承服务商归属（ownerId=provider.ownerId，isPublic=provider.isPublic||ownerId==0）。④一次性数据治理：启动迁移 migrateMultimodal 里把历史 owner_id=0 && is_public=0 的已启用模型标为公用（gateway_config migrate_v131816_sys_models_public 打标只跑一次）。⑤连带修复：测速与多通道探针原来固定用 sharedClient 直连，v1.318.15 的「绑定代理」根本没覆盖到它们（绑定代理的服务商一测速必超时失败），现全部统一走 UpstreamClient.getClientForProvider。"),
                Triple("v1.318.15", "代理设置上线（HTTP/HTTPS/SOCKS5 + 绑定服务商多选）",
                    "①新增「代理设置」页（导航项 proxies，位于「智能体运维」分组）：可新建/编辑/启停/删除/测连通的出站代理，支持 HTTP · HTTPS · SOCKS5，可选填代理认证账号密码（保存后密码不回显，编辑留空保持原密码）。②绑定服务商多选：一个代理可同时勾选多个服务商，被绑定的服务商出站请求一律走该代理；同一服务商命中多条已启用代理时取 id 最小的那条；未勾选任何服务商则该代理不参与出站。③四条出站路径统一生效：主转发、调度大脑、连接预热、拉取服务商模型列表与测速全部走同一「按服务商→绑定代理」判定（UpstreamClient.getClientForProvider + 启动时注入的代理解析钩子），不再只有主转发走代理。④代理客户端按档案缓存为独立 OkHttpClient，构建时不再临时改写全局 currentConfig，杜绝并发下 A 服务商的代理套到 B 的请求上；代理变更后自动清缓存立即生效。⑤权限收紧：代理属基础设施敏感信息（地址/端口/账号），仅管理员可读可改可测，普通用户读到的代理列表为空。⑥服务商模型同步（/v1/models）：绑定了代理的服务商先走绑定代理，再回落直连与旧代理开关。"),
                Triple("v1.318.14", "官网首页恢复 + 入口纯前端分流", "①问题根因：v1.313「页面层不再鉴权」把 get(\"/\") 直接改成返回 WebUi.devHtml()，官网首页 landingHtml() 从此无人调用成死代码，未登录访客也落进控制台壳，站长以为「官网没了/被和谐了」。②修复：新增显式路径 /landing 返回官网首页；get(\"/\") 改为返回 WebUi.portalHtml() 纯前端分流门户——localStorage 有 qt_token 就 location.replace('/admin')，没有就去 '/landing'。服务端依旧不做任何鉴权，完全遵守 v1.313 铁律（在拿不到身份的页面请求上做判断只会把管理员锁在门外）。③兜底：无 JS 环境时门户直接列出「进入控制台 / 查看官网首页」两个按钮，绝不白屏。④官网内容补齐：新增「MCP 工具对接」功能卡与「✅ 支持 MCP 对接」徽章，机器人接入卡片补写说明。⑤入口清单：/ 门户 · /landing 官网 · /admin 控制台 · /dev 开发者面板 · /app 用户壳 · /login 登录。"),
                Triple("v1.318.13", "MCP 账号授权码打通 + 全站 MCP 管理 + 节点 MCP 标记", "①6 位账号授权码（新表 mcp_tokens）：网页个人中心一码通用——群里发「账号授权码 123456」即绑定登录，MCP 客户端填 Authorization: Bearer 123456 即按你的身份调用本站 MCP；支持生成/轮换/停用/删除，记录最近使用时间。旧的「QQ 绑定码」文案与一次性 5 分钟码保留兼容。②MCP 鉴权升级：两处 /mcp 端点（网关端口 18889 与 Web 端口）统一按 6 位授权码 → API Key → 会话 顺序解析身份；不带任何凭证改为「匿名只读降级」（可查询 tools/list 与只读工具，写/改类一律拒绝并提示怎么拿授权码），不再直接 401。③账号上下文自动注入：initialize 的 instructions、tools/list 与 tools/call 响应都附 _context（用户名/角色/余额/可用工具范围），外部 Agent 每次发话自动带上，不用再问「我是谁」。④工具清单按身份裁剪：匿名=只读且非管理员专属；普通用户去掉管理员专属；管理员全量。⑤后台 MCP 管理页重做：新增「本站 MCP 服务」卡片（管理开关一关全站拒绝、接入地址一键复制、工具总览四类计数、查看全部工具清单），新增「我的账号授权码」卡片（生成/轮换/停用/删除/最近使用），服务器列表加全选与批量启用/停用/删除。⑥首页节点卡片：标题加「本站支持 MCP 对接」徽章，每个节点行下都给出该节点的 MCP 地址（同域名 /mcp）可一键复制。⑦SandboxEngine 动态 MCP 工具（服务器名__工具名）此前落到 else 支被当成 user/read 放行，现显式提级 user/modify 与 mcp_call 口径一致。"),
                Triple("v1.314.0", "调度大脑升级：会看战绩预判、不按速度乱切、返回体自己体检", "①真实战绩分档（根因）：原来只有总成功率，一个模型纯文本很稳、带 tools 就崩，总账被摊平看不出来。ModelUsageStats 现在按需求分档记录 toolCalls/toolOk、visionCalls/visionOk、audioCalls/audioOk，并单记 emptyReply（200 空回复）、truncated（finish_reason=length）、toolMiss（带工具没发起调用）。综合分也改成分档：工具请求里该档成功率占 70%、总成功率占 30%（样本≥3 才启用）。②返回体自判（新增 inspectResponse）：HTTP 200 不再等于成功。空回复、tool_choice=required 却没 tool_calls → 判硬失败，直接换下一个模型，绝不把假成功发给用户；tool_choice=auto 模型选择直接回答 → 只记软信号不打断；finish_reason=length → 记截断。连续 2 次语义失败自动撤销该模型 TOOL 实测位（degradeChannel），等探针复测恢复，避免它继续被当“能干活”。③切换护栏（新增 applyStickyGuard）：当前模型健康、满足本次能力、没连续失败时，挑战者综合分必须领先 ≥12 分（qtai_sj_switch_margin，可配）才允许换；当前模型该档成功率≥80% 时阈值自动再抬 50%——越稳越不折腾。日志打印保持/切换的真实分数对比，不再“快一点就换”。④大脑提示词加三条硬规则：标了 current 的模型稳定就继续用、禁止为 ttft 换人；toolCalls≥3 且 toolRate<0.5 的工具请求一律不选；emptyReply/truncated 多的只做最后备选。候选数据新增 toolRate/visionRate/emptyReply/truncated/toolMiss/current。⑤通道标记持久化（真 bug）：healthCache 是内存，管家补测出来的工具/图片通道位只 merge 不落盘，重启就没了（speed_history 只有全量测速才写）。新增 cap_channel_mask_v1 独立掩码配置，merge/degrade 后 15 秒节流落盘，启动 warmup 时与 speed_history 按位并集恢复。⑥巡检补测做到极致：工具通道不再看声明，池内缺位就真探（声明会骗人、探针不会）；新增图片通道复测（supportsVision 缺位即补一张 1x1 PNG 探针）；单轮补测上限默认 10 个（qtai_sj_steward_mask_probe_max），工具 6 小时、图片 24 小时各一套节流；巡检摘要分列工具/图片实测通过名单。⑦后台管家卡片新增：图片复测间隔、单轮补测上限、切换护栏开关、允许切换的最低分差。"),
                Triple("v1.313.12", "弹窗配色重做：底部按钮条去掉纯白贴纸感", "①用户实拍取证（1260×2800 截图取色）：浅色+玻璃模式下，弹窗面板透出底下被蒙黑的页面，实测是 #D2D2D2 灰块；主体里的分组卡片是不透明浅灰 #F3F5F7；最底下按钮条又是纯白 #FFFFFF —— 灰叠灰再压一条白，三色拼接，所以「保存/取消」那块看着像贴了张白纸。②根因：.modal-foot 写死 background:var(--surface)，浅色主题 var(--surface)=#FFFFFF，它在半透明面板上就是一块不透明白条；同时玻璃模式 [data-glass=on] .modal-box 用 68% 白 + blur 叠在黑色遮罩上，整块发灰（与 v1.313.6 抽屉糊成一片同一类问题）。③修法：弹窗在玻璃模式下强制实心（与抽屉同策略），只留投影表达悬浮；.modal-foot 背景改透明、只留一条 1px 分隔线，自然继承面板色，浅色/深色/玻璃三种主题都不再有白条；标题区补一条同款细线，上下呼应。④按钮重排：取消（描边次级）在左、保存（实心主色）在右，桌面右对齐定宽，手机端保存 flex:1 撑满、取消定宽 88px、高度 42px，拇指区更好点，保留 safe-area 避让。⑤浅色弹窗分组卡片由 --inset(#F4F5F7，与页面底色同值、铺在白弹窗上发脏) 换成 --surface2(#EDF0F3)，输入框反而改白底，形成「白字段—浅灰分组—白面板」三层，层次清楚不再灰套灰。"),
                Triple("v1.313.11", "调度大脑输出解析与归一化（不再把字段名当模型名）", "①线上实测：40 分钟内出现 2 次「大脑选了候选外的 key，作废」——小模型当大脑时普遍只回裸模型名（deepseek-flash），而校验要求完整 key（2::deepseek-flash），于是每次都作废回退确定性排序，等于大脑白烧一轮 LLM 还不起作用。现在新增 normalizeChosen：裸名按候选项后缀反查，唯一命中即补全（日志打印归一化结果）；同名多服务商存在歧义时不猜，仍按原逻辑作废。②System Prompt 增加硬性要求：key 必须原样照抄候选数组的 key 字段，不要只写模型名。③线上取证发现更深的坑：大脑回的内容若走正则兜底，旧正则会先把 JSON 字段名 key 当成模型名，日志表现为「大脑选了候选外的 key，作废」——解析层先归一半角/全角引号，再按 \"key\":\"值\" 精确取值，最后才退回 x::y 与裸模型名（并排除 key/why/model 等保留词）。"),
                Triple("v1.313.9", "大脑候选收窄 + 修掉「加回恢复的」断链", "①线上实测发现：qtai-sj 带 tools 的请求，大脑候选报的是全站 56 个启用模型（池内 6 + 池外 50），意味着大脑仍可能把用户指定的池外模型顶上来 —— 这正是「明明池里好好的，它突然跳去别的」的残余根因。现在：池内有健康模型时，大脑候选只收窄到强制池（健康优先），池外模型仍保留在故障转移链条里兜底，但不再参与首选决策；日志新增「候选收窄到强制池 N 个」。②修 v1.303 遗留真 bug：巡检只测池内模型，而被移出的模型已不在池内 → 永远不进入 measured → auto_readd（恢复自动加回）条件恒不成立，等于「加回恢复的」根本没实现（线上 03:14 移出的 deepseek-flash 再没回来过）。新增 qtai_sj_steward_pending_readd 待复检清单：移出时登记、每 30 分钟补测一次（单轮最多 8 个）、健康即加回池尾并移出清单、模型被删/停用的自动清出清单。③巡检摘要统计口径修正：measured 现在含补测的池外模型，摘要改按「池内模型」计数，并单列「待复检 N 个」，避免虚报巡检数量。"),
                Triple("v1.313.8", "能力感知调度（Capability-Aware Routing）+ 真实调用统计 + 综合分调序", "①根因（綦桐亲述）：智能调度大脑只拿到 TTFT/TPS/健康/通道数，Prompt 也只说\"优先延迟低/TPS高\"，完全不知道这次请求要什么能力。带 tools 的 Agent 请求被切到\"快但不会函数调用\"的模型 → 任务崩 → 故障转移再跳到另一个同类模型，即\"有脑子跟没脑子一样\"。②新增 CapabilityRouter：从请求体识别 Need（tools/functions/tool_choice/tool 角色消息 → 工具调用；image/audio/video 内容块 → 多模态；估算 token → 上下文护栏），从 channelMask 实测位 + supports* 声明解析 Cap（2=实测 1=声明 0=未知），按\"上下文装不下 > 能力满足度 > 健康 > 综合分\"四层排序。③pool/primary/兜底池全部过能力关：强制池顺序仍尊重用户排布，但把\"能干的\"整体提到\"未知的\"之前；兜底池也不再按纯速度取前 12 个，否则能力分层白做。④新增 ModelUsageStats 真实调用统计（calls/ok/fail/failStreak/延迟EMA），每次真实转发成功或失败都记录，60 秒落一次 gateway_config（不动表结构，上限 400 个模型）。⑤SmartDispatcher 改造：Prompt 改成三条硬规则（工具/多模态/上下文）+ 真实成功率优先；决策缓存按\"用户+需求签名\"分别缓存，避免工具请求复用纯文本决策；对大脑输出做程序级校验，选中模型不满足能力需求直接作废并回退确定性排序。⑥综合分 0~100 = 真实成功率 40% + 速度 30% + 能力可信度 20% + 权重 10%，用于排行榜与池内调序；管家调序从\"纯 TPS\"升级成\"综合分 + 滞后保护（分差≥6 或相对高 25% 才挪）\"。⑦修复 v1.304 遗留真 bug：applyStewardHealth 用 h.copy() 整体覆盖 healthCache，而巡检只测文本通道(channelMask 恒 0)，等于每 5 分钟把全通道测速的工具/图片结果全部抹掉 —— 这正是能力数据不可信的根因，现改为\"新记录没带实测位就继承旧掩码\"。⑧管家新增工具通道实测（默认 6 小时一次，只测池内缺位模型，max_tokens=32），通过则 mergeChannelBit + 回写 supportsTool。⑨后台：排行榜新增\"综合分/真实调用\"两列（真实调用显示 ok/calls 与百分比，hover 看延迟 EMA），管家卡片新增\"工具通道实测间隔/严格模式\"配置项与\"池内能力明细表\"（✓实测 ~仅声明 ?未知）。"),
                Triple("v1.313.5", "UI 微调：字号比例回调到正常区间", "①背景：v1.313.4 禁用浏览器自动放大后，之前为对抗放大而设的极端比例（分组标题 10px vs 菜单 16px，差 1.6 倍）变得错位，看起来像两个世界。②调整：分组标题 10px→12px 并去掉 opacity/字距、字重 400→500；菜单项 16px→15px、字重 500→400、padding 11px→10px。③效果：分组标题 : 菜单项 = 12:15（约 0.8 倍），这是正常的一级/二级菜单比例。④text-size-adjust 保护全部保留，不会被浏览器再放大"),
                Triple("v1.313.4", "紧急修复：禁用移动端浏览器自动字体放大（Font Boosting）", "①用户反馈：分组标题「模型供给」15px，而下面的「服务商/模型」却是 45px —— 这个比例光靠 CSS 写不出来，因为 CSS 里写的是 10px 和 16px。②真根因：手机 Chrome / 夸克 / UC 等浏览器在「窄容器 + 短文本块」时会自动把字号放大 2~3 倍来方便阅读。本站侧边栏只有 238px 宽，「服务商」这种 3 字条目被放大到 40px+，而「模型供给」因在 summary 里宽度不同只放大到 15px —— 两种元素被浏览器做了不同倍数的放大，才出现荒唐比例。③修复：html 和 body 加 text-size-adjust:100%!important（-webkit- / -moz- / -ms- 三个前缀全写），彻底禁用浏览器自动字体缩放；同时给 .nav-group / .sidebar nav a / .sidebar nav a b 追加 -webkit-text-size-adjust:none;text-size-adjust:none 双保险。④教训：CSS 里写的 font-size 只是请求值，手机浏览器可以改。排查「字号不对」时，第一件事不是改 CSS，而是先查 text-size-adjust 是否被浏览器覆盖"),
                Triple("v1.313.3", "UI 修复：分组标题与一级菜单的字重/字号关系搞反了", "①用户反馈：分组标题「模型供给」那几个字太大太显眼，而它下面的服务商/模型等一级菜单反而偏小 —— 视觉层级完全颠倒。②查因：一是 .nav-group 上一版被写成 font-size:11px + font-weight:600 + letter-spacing:.08em，中文字在粗体加字距下视觉体积暴增，反而压过 15px 常规体的一级菜单；二是 .nav-fold[open]>summary{color:var(--text)} 让展开状态的分组标题从灰色变成亮白色（7 组默认全展开 → 7 个标题全部高亮），这是「展开后字显得特别大」的直接原因。③修复：.nav-group 降为 font-size:10px + font-weight:400 + letter-spacing:.02em + opacity:.75，彻底弱化；.nav-fold[open]>summary 改为 var(--muted) 保持灰色不高亮；一级菜单 .sidebar nav a 提升到 font-size:16px 且 color 由 --muted 改为 --text（正文色），让菜单项成为视觉主体。④层级定型：分组标题 10px/400/灰 → 一级菜单 16px/500/正文色 → 选中态 primary 色加粗，三层区分清晰。"),                Triple("v1.313.2", "UI 修复：字号放大 + 底部导航补齐 4 项 + 首页独立置顶", "①左侧菜单字号 13px→15px、行高 padding 8px→11px、图标 15px→17px，分组标题 10px→11px 并加粗；侧边栏宽度 212px→238px 配合放大后的字号，避免文字挤压换行。②底部导航原来是硬伤：dev 壳只写了 3 项（首页/服务商/模型）、用户壳只有 2 项（首页/内置聊天），注释却写着「精简为4个核心」。现两壳统一 4 项：首页 / 聊天 / 用量 / 我的，与侧边栏 data-page 对齐，switchView 高亮不会错位。底部导航字号 10px→12px、图标 17px→22px、加 justify-content:center 与 padding-bottom:env(safe-area-inset-bottom) 适配全面屏手势条。③首页原来被塞进「账户」分组（dev 壳）和「概览」分组（用户壳）最后一项，要点开折叠才能看到。现提取为独立置顶项，加 .nav-home 样式：圆角卡片、常驻可见、带 --surface2 底色与 --text 主文字色，与分组项视觉区分；用户壳同时删掉只剩一项的「概览」空分组。④实测：底部导航 4 项顺序正确；两壳侧边栏首项均为首页且不进任何折叠组；折叠组 7 个默认全展开。"),                Triple("v1.313", "架构纠正：页面层不再做鉴权（管理员功能消失的彻底根治）", "①连续两次事故的共同病根：本项目的登录态是 localStorage.qt_token + 前端 fetch 手动加 Authorization 头，浏览器做页面导航时既不带这个头也不带 cookie（登录接口从未 Set-Cookie）。所以任何在页面路由里调用 call.authUser() 的判断，对浏览器而言永远是未登录——v1.311 把 / 改成按角色分流导致管理员只剩 14 项导航，v1.311.2 给 /dev 加登录校验导致点开发者面板直接被踢回登录页，两次事故根子完全一样。②正确架构：页面路由只负责发页面，一律返回全量开发者壳（33 项）；身份与角色由前端 JS 调 /api/auth/me 拿，壳的切换纯前端完成。真正的安全边界在 API 层——每个 API 都校验 token 与角色，页面层做强鉴权既无效（可绕）又必然把管理员锁在门外。③/、/admin、/dev 三个路由现已完全等价，都返回全量骨架，裸请求实测均 33 项导航；/app 保留用户壳兼容旧链接。④前端壳判定：currentShell() 按 __SHELL__（显式指定）> localStorage.qt_role（本机缓存角色）> 默认 user 的优先级返回；新增 setRole/applyShell/syncRole/toggleShellView。⑤applyShell 改为按角色隐藏导航项，不再弹窗拦截跳转：管理员看到全部 33 项、普通用户只看到 14 项，不满足条件的 .nav-fold 折叠组整体隐藏。⑥「开发者面板 / 查看用户视角」改为纯前端 toggleShellView() 切换，不再 location.href 整页跳转——整页跳转会丢失请求上下文，正是原来被踢登录的直接原因。⑦/api/auth/me 成功后写入 qt_role，刷新页面也能正确判定壳。⑧实测：裸请求 /、/admin、/dev 全部 200 且 33 项导航；五场景角色判定全部正确（管理员 33 项 / 普通用户 14 项 / 查看用户视角 14 项 / 切回开发者 33 项 / 刷新后仍 33 项）；权限边界实测普通用户访问 /api/admin/cards 与 /api/admin/subs/watermark 均 403、管理员均 200。⑨教训升级：判断『能不能看』的最佳位置永远是数据出口（API），不是页面入口（HTML）。页面层鉴权除了把自己锁在门外，什么也防不住。"),                Triple("v1.311.2", "紧急修复：管理员登录后功能全消失（双壳衔接事故）", "①事故现象：站长登录 ai.jili5.cn 后，左侧导航只剩 14 项个人功能，服务商/模型/用户管理/终端/日志等全部看不到，像是「源码被删」。②源码核实结论：v1.311~v1.311.1 只做增量，src 下 .kt 从 113 个增至 114 个、总行数 46491 → 47157（+666 行）、34 个页面容器一个不少，无任何功能被删除。③真根因一（v1.311 Step5 双壳设计缺陷）：adminHtml() 被改成 shellHtml(false) 即用户壳，而 get(\"/\") 和 get(\"/admin\") 对所有登录用户一律返回 adminHtml()，导致管理员也被降级到 14 项用户壳。④真根因二（更隐蔽）：get(\"/\") 原先只从 Authorization 请求头取 token，不读 qt_session cookie；浏览器登录只带 cookie，于是管理员直接打开域名落到官网首页，导航为 0 项，看起来像「功能全没了」。⑤修复：get(\"/\") 改用 call.authUser(database)（同时支持 Authorization 头与 qt_session cookie），按角色分流——管理员→devHtml()（33 项全量导航）、普通用户→adminHtml()（14 项）。get(\"/admin\") 同样按角色分流，并支持 ?shell=user 让管理员临时查看用户视角。⑥壳判定权威化：WebUi 注入 window.__SHELL__='dev'|'user'，AdminJs1.currentShell() 优先读它，URL 前缀仅作兜底——否则管理员在 / 上拿到 dev 壳却被前端判成 user 壳，点运维页会被弹窗拦截跳 /dev。⑦补齐 dev 壳缺失的 5 项：chat(内置聊天)/keys(API密钥)/memory(记忆)/kb(知识库)/tickets(工单) 原先被划进用户壳，管理员在开发者壳里根本点不到；新增「个人与内容」折叠组收纳，并将死链「返回用户面板」指向 /admin?shell=user 改名「查看用户视角」。⑧实测四场景：管理员 / 带 cookie → 200、33 项、含 terminal、shell=dev；普通用户 / → 200、14 项、无 terminal、shell=user；普通用户 /dev → 401 提示仅开发者可见；未登录 / → 200 官网首页。⑨教训：双壳改造不是「换个导航数组」那么简单，登录落地页的角色分流与凭证读取方式必须同步改，否则管理员会被自己做的隔离墙关在门外。"),
                Triple("v1.311", "数据隔离 P0 修复·会话越权封堵 + 六表补属主 + 管家按用户分实例", "①P0-1 跨用户越权（安全漏洞）：/api/conversations/{id} 的读/删/改名/改消息/压缩 5 个接口原先只校验登录、从不校验会话归属，任意登录用户拿到会话 ID 即可读删他人会话。新增 http/Ownership.kt 统一归属层（本人/管理员可访问，他人一律 404 不泄露资源存在性，user_id IS NULL 的历史公共会话保持向后兼容），5 处路由全部接入；Database.kt 补 getMessageById() 做消息级双重校验。实测他人会话 5 个接口全部 404、本人仍 200。②P0-2 六表补属主列：qq_bots/weixin_bots/mp_bots/scheduled_tasks/mcp_configs/chat_messages 补 user_id（0=全局、N=用户私有、chat_messages 允许 NULL 表示历史公共行），并回填历史数据（UPDATE chat_messages SET user_id = conversations.user_id，实测 8/8 全部回填零遗漏），补 7 个索引。③P0-3 qtai-sj 管家按用户分实例（真根因）：原实现只跑全局池，而转发优先读 user:{id}:forced_pool_keys，导致普通用户配了强制池管家从来没巡检过。改为注册表模式 instances: userId -> Job，启动时扫库批量挂载所有配了池的用户，用户在池上做任何操作即刻 attach/detach。实测 11 个用户实例并行独立巡检（user24 清掉 2 个失效 key、user31/user68 各清 1 个），互不串台。④三道保护：协程上限默认 200 超出按 LRU 淘汰、写入全部走版本号乐观锁禁止裸 setConfig、手动静默期默认 180 秒。⑤裸写 100% 收口：ActiveModelWriter 新增 versionKey(userId)/activeKeyName/poolKeyName/manualKeyName/markManual/manualAt，以及后台任务专用写入口 setActive(userId,key,reason)、setPool/removeFromPool/appendToPool/reorderPool（全部带回读校验，写失败不再报成功）；QtaiSjSteward(6处)/V155Ext2(5处)/SkillExecutor(3处)/Main.kt(2处)/GatewayService(1处) 全部迁移，全仓裸写清零。⑥智能体点灯跨用户污染修复：gateway_forced_pool/gateway_active_model/failover_switch 原先无论谁调用都写全局池，普通用户一次操作就能改掉全站路由，现按作用域隔离（管理员→全局，普通用户→仅自己的池）。⑦steward 接口作用域化：GET /api/qtai-sj/steward?userId=N 查指定用户状态，返回新增 instances/instancesDetail/maxInstances/manualGraceSec 运维总览，POST 的 action=run 支持 userId 定向巡检。⑧实测验收 8/8：版本 1.311、/v1/models 200、11 个管家实例运行中、静默期 180s/上限 200、越权 GET/DELETE 全 404、启动零异常。⑨Step4 余额加减覆盖+改名+额度包剩余可调：Database 新增 setBalance(admin_set 必留痕)/adjustBalance(余额不足拒绝)/renameUser(2~20字查重)/setSubQuotaRemaining/subPackWatermark/userSubscriptions；五接口 balance/add,sub,set + user/rename + user/sub/quota/set，reason 全必填否则 400，全写 balance_log 与 op_logs，改自己余额需 confirmSelf=true；另加 /api/admin/subs/watermark 与 /api/me/subscriptions（用户侧服务端裁剪 price）。⑩Step5 双壳：WebUi 侧边栏抽成 navHtml(dev)，用户壳 14 项零运维页泄漏、开发者壳 28 项分 6 组 details 折叠，底部导航按壳隔离，shellHtml(dev) 共用骨架而 34 个页面渲染函数一行未动；新增 GET /dev（未登录 302→/login、非管理员 403 页、管理员正常）；AdminJs1 switchView 加壳判定，AdminJs3 启动解析 ?p= 直接落地。⑪Step7/8 Agent 回放：新增 AgentReplay.kt（实库无 run_id/seq，用 agent_traces.trace_id 当 runId、bot_events.id 作步骤序，解析 role=step 与 role=audit）四接口 runs/active、traces/recent、runs/{id}/replay、runs/{id}/cancel，全部校验 trace 归属（不存在一律 404），高危工具标 risk=high。⑫移动端 CSS：nav-fold 折叠组、resp-table 窄屏转卡片、pre 强制 max-width+overflow-x、modal-box max-height:85vh。⑬修正补丁与实库不符三处：users/model_subscriptions 无 updated_at、model_sub_packs 排序列是 sort 不是 sort_order、model_subscriptions 是 enabled 不是 is_enabled、addBalanceLog 实为 4 参。⑭最终验收 28/28 全通过。"),
                                Triple("v1.310", "强制池点灯实时切换彻底修复·qtai-sj 池序不再忽略点灯值", "①真根因：buildAttemptModels 的 qtai-sj 分支直接 return 强制池顺序、完全不看 modelId，点灯写入的 active 对 qtai-sj 100% 无效；叠加管理员/智能体点灯只写全局而 resolveModelId 优先读用户级，以及 pinActiveModel 不校验返回值。②新增 ActiveModelWriter 统一读写层：管理员点灯=全站语义（写全局+清空所有用户级 active+版本号+1）、普通用户点灯=个人语义，全部校验写库结果、失败明确报错。③buildAttemptModels 核心修复：点灯模型置首、其后才是池内其余按序。④SmartDispatcher 加 invalidate()，点灯清 20 秒大脑决策缓存。⑤新增 GET /api/gateway/forced-pool/status（effectiveActive/globalVersion/runtimeServedKey/brainEnabled，排障一眼定性）。⑥前端乐观点灯：点击立即标亮+呼吸动画+防重复+失败回滚+3 秒轮询校正。⑦点灯校验模型必须真实存在且已启用，否则 400 防幽灵模型。⑧修 README 洗串遗留 v1.31.2186。实测验收 10 条全绿：第 1 条请求即命中/20 并发全同模型/不存在模型 400/跨 30s 大脑缓存不变/测速后不变/流式故障自动切池下一个/status 双端一致/错误模型 20ms 快速失败。"),
                                Triple("v1.309", "版本号单一来源治理 + 补全 v1.303~v1.306 缺失的更新日志 + 发版闭环铁律", "①用户报「系统检测到 v1.128」：全量排查确认 v1.128 只是 README/Database 里的历史更新日志条目与历史代码注释，属正常保留，不是版本不一致。②但排查扒出 3 处真正硬编码残留：McpServer.kt 的 SERVER_VERSION 写死 1.264；Main.kt 两处 /mcp 端点 JSON 里 version 写死 1.264；SandboxEngine.kt 的 git_version 沙盒命令 db.getConfig(app_version) 兜底默认值写死 1.218——而库里根本没有 app_version 这个键，所以一直会报 1.218 旧版本。三处全部改为引用 AppInfo.version 单一来源。③补全漏版：v1.303~v1.306 四个版本当时只编译部署了 jar，Git 里没有任何 commit/tag，README 与 Database 更新日志也全部缺失；本次按代码里的 v1.303b/c/d 注释与其实际实现还原四条日得补入两处。④DEV_GUIDE 写入两条铁律：版本号单一来源（只改 Models.kt 的 AppInfo.version 与 build.gradle.kts 的 version，禁止 sed 全局替换，附验证命令与历史事故记录）；发版闭环（version 变了就必须当轮 commit+tag+push+Release+更新日志，附防孤岛自检命令）。⑤自检实测：硬编码字面量扫描仅剩 Models.kt 一处真实来源。"),
                                Triple("v1.306", "qtai-sj 线路管家卡片接入首页 + 骨架定型", "把后7×24巡检能力接到首页卡片（仅管理员可见）：展示巡检运行状态/上次巡检时间/池内模型数/手动操作保护剩余时间/上次调序状态/上轮结果摘要，并提供启用开关、巡检间隔、连续失败移出阈值、自动恢复加回、自动调序、排行榜第一自动入池六项配置，以及「立即巡检一次」手动触发。此版本为线路管家卡片的最终骨架，后续 v1.307 修复其渲染时序问题。"),
                                Triple("v1.305", "巡检引擎自愈与调序稳定性打磨（v1.303b-d 合并稳定化）", "①失效 key 自愈：池内模型已被删除时直接清出池，不再每轮报「失效 key N 个」。②滞后保护防抖动：测速本身波动大，若每轮严格按 TPS 重排会导致池顺序反复翻转，改为只有新排序明显优于当前才调整。③调序冷却：默认 20 分钟内不再重复调序，避免高频重排造成线上流量来回跳。④布尔配置统一读取：所有开关统一按兼容语义解析，避免字符串/布尔混用导致配置读错。"),
                                Triple("v1.304", "测速结果进 healthCache 专用通道", "新增 applyStewardHealth 单模型测速回写方法：线路管家只测故障池内模型，把每次单模型测速结果直接写入 healthCache，而不触发全站 refreshHealthCache（全站测速要几十分钟且会打爆上游配额）。同时保持与全站测速一致的字段语义（healthy/TTFT/TPS/失败原因/通道掩码），保证首页排行榜与巡检数据同源可对账。"),
                                Triple("v1.303", "qtai-sj 自主线路管控引擎（QtaiSjSteward）", "新增后7×24值班的线路管家：定时（默认 5 分钟，最小间隔保护 3 分钟）只测「强制故障池内」模型，模型确认挂了（连续失败达阈值）立即移出池且不受手动保护限制，恢复后自动加回池尾，并按测速结果自动调序（快的前）。改 gn 逻辑：仅在链路有实际变更时才写 gateway_logs（该表只留 30 条），避免刷屏；用户手动调序/点灯后 30 分钟内不自动调序，避免覆盖人工选择。与 v1.299 SmartDispatcher 实时决策层分层协作：管家刷新数据、大脑做决策。"),
                                Triple("v1.308", "Agent 引擎页「加载超时」根治 + 内置技能自带播种 + 技能目录持久化", "①Agent 引擎页永远显示「⚠️ 加载超时（12秒未响应）」的真正根因：av2LoadStatus() 只在「验收试跑」页签分支里被调用，默认的「概览」页签从不调用它，导致顶部 #av2Status 占位「加载中…」永不替换，12 秒后被全局加载守护改成加载超时——而概览表格、工具、技能其实都已经正常渲染，纯粹是状态条这一处被漏掉。修复：loaders.agentv2 进页面即调用 av2LoadStatus()，与页签切换解耦。②解决「系统不自带工具技能绑定」：新增 BuiltinSkills.kt，启动时若 skills 目录不存在或为空则自动播种 6 个内置技能（模型健康诊断 gw-model-health / 路由切换 gw-route-switch / 配额余额 gw-quota-check / 沙盒执行 sandbox-run / 定时提醒 reminder-proactive / 密钥管理 apikey-admin），每条都把「何时用 + 调哪个已注册工具 + 参数怎么给 + 失败怎么兜」写清楚，命中触发词即注入可执行作业指导书；已存在的同名技能目录一律跳过，绝不覆盖用户改动。技能数由 0 变 6。③技能目录持久化：过去 SKILLS_DIR 默认相对路径 skills 指向容器内 /app/skills，而该路径无挂载卷，容器一重建技能全丢。现 compose.yaml 与档案环境变量统一设为 SKILLS_DIR=/data/qitong/skills，落在已挂载的数据卷内，重建不丢。④按钮健壮性：toast() 增加 #toast 元素空值守卫，避免元素缺失时抛 TypeError 导致后续点击逻辑整段中断（表现为按钮点了没反应）。⑤实测：/api/agent-v2/status 返回 skillCount 6；页面横幅 v1.308；Agent 引擎页 hasTimeout=false、loadingLeft=false、状态条显示「装配：已装配 · 沙盒：proot · 工具：18 · 技能：6」；五个页签（概览/运行轨迹/工具技能/子Agent/验收试跑）全部正常渲染，零 JS 报错。"),
                                Triple("v1.307", "修复 qtai-sj 线路管家/智能调度大脑卡片永远「加载中」+ 版本号硬编码治理", "①根因：首页 loaders.dashboard 中 renderSmartDispatch()/renderSteward() 在 box.innerHTML 赋值之前就被同步调用，此时 #sdBody/#stwBody 尚未存在于 DOM，函数内 if(!el) return 直接静默退出，占位符永远停在「加载中」，12 秒后被 v1.218 全局守护替换成「加载超时（12秒未响应）」——表象像网络挂起，实际是纯前端时序 bug，接口一直 200 正常。②修复：把两个渲染调用移到 box.innerHTML = [...].join() 之后（并加 st.isAdmin 守卫只给管理员渲染管家卡片），此时元素已真实存在。③防御加固：renderSteward 在 DOM 缺失时不再静默 return，改为最多 10 次 / 300ms 间隔的有限重试（约 3 秒上限，避免无限定时器与内存泄漏），仍不存在才放弃。④版本号治理：AppInfo.version 此前硬编码 1.306 未随 build.gradle.kts 升级，导致部署新 jar 后 /api/status 仍返回旧版本号，令人误判发布失败；现统一为 1.307，并保持单点定义（新增版本输出点禁止再写字面量）。⑤实测：容器重启后 /api/status 返回 1.307，管理员首页两张卡片均正常渲染（巡检运行中 / 池内 6 个 / 上轮结果，智能调度下拉正常列出模型），stwTimeout=false。"),
                                Triple("v1.290", "安全统一防护层 + 真实时终端 + 智能体工作模式进化", "①新增 SecurityGuard.kt 统一安全层（292 行，零DB依赖）：IP 环形60秒滑窗限流（桶上限20000惰性清理）/ 登录防爆破同IP连续5次失败锁15分钟且在校验密码前拦截 / SSRF 校验（协议白名单+拒绝内网回环保留地址+拦十进制IP绕过2130706433+十六进制0x+禁URL内嵌认证+禁.local/.internal/.localhost）/ 入站token常量时间比较。②修复三个新漏洞：V4 /api/channels/{id}/inbound 的 secret 为空时直接放行导致免鉴权烧钱（现加限流60/min/IP+渠道id派生token校验）；V5 /api/skills/import 可SSRF内网（现加validateOutboundUrl+禁跟随重定向防302绕过+响应体2MB上限+20/min/IP限流）；V6 登录爆破只告警不锁定（现自动锁15分钟返回429并提示剩余次数）。③真实时终端：TerminalManager 异步任务改增量缓冲（读线程每读4KB立即写入线程安全缓冲，上限512KB，snapshot/deltaFrom 随时可取当前输出）；新增5接口 run-async启动返回taskId / stream SSE每300ms推增量（心跳防代理30s断连、单连接30分钟硬上限、额外接受?token=解决EventSource无法带Authorization头）/ async-status结构化轮询兜底 / async-list任务清单 / async-stop主动中止（SIGTERM→1.5s后SIGKILL）；后台终端视图新增实时终端面板（命令输入+滚动输出+状态标签+磁盘/内存/容器/负载/进程/测网速快捷按钮，SSE失败自动降级800ms轮询）；异步任务表加容量护栏（>60惰性清理、>200拒绝）并修正cleanupAsync计时口径（原来用startedAt导致长任务刚结束就被清）。④智能体工作模式进化 AgentWorkMode 五层：planFirst先规划（复杂请求产出6步内计划注入上下文）/ reflectEvery每4轮自检（已完成哪几步还差哪几步）/ selfHeal失败自愈（失败回灌结构化信息，同工具签名允许换参重试1次防死循环）/ planNudges未完成追问（looksFinished双判完成词vs待办词，最多追问2次）/ 无进展检测（连续2轮同签名触发换思路）。渠道差异：QQ/微信全开，内置聊天关规划与追问保自愈。"),
                                Triple("v1.289", "紧急安全修复：关闭开放注册 + 收紧管理接口权限", "①V1 公开注册默认关闭：/api/auth/register 默认拒绝开放注册，仅邀请码或管理员 setConfig allow_public_register=true 可注册，杜绝「注册即得 shell」。②V2 Linux 系统接口收紧为仅管理员：/api/linux/distros|create|exec|sessions|delete 全部加 role==admin 校验，普通用户无法再经 proot 开 shell。③V3 网关配置接口仅管理员：/api/config GET 加 admin 校验，普通用户不再能读到服务商/密钥/余额等全局配置。背景：2026-12-03 检测到攻击 183.226.141.72 批量注册 probe* 账号后经 /api/linux/exec 开 shell。"),
                                Triple("v1.288", "实测通道回写：checkbox 勾选状态与测速结果对齐", "①根因：模型编辑弹窗中 checkbox 勾选状态依赖 supportsVision/Audio/Video/Tool 四字段渲染，providerToMap 未输出这四个字段导致勾选状态丢失、与实际测速结果不一致。②修复：AdminApi.providerToMap 补 supportsVision/Audio/Video/Tool 四字段供前端渲染；测速逻辑末尾将本次实测通过的通道写回 database.updateModel(model.copy(supportsVision = visionOk, supportsAudio = audioOk, supportsVideo = videoOk, supportsTool = toolOk))，仅当任一字段与实测不一致时才更新。③日志：回写时打印 [SpeedTest] 回写实测通道 便于排查。"),
                                Triple("v1.286", "断链监控归因：agent_runs 落库 end_reason + 真断链率口径修正", "①根因：v2 引擎灰度后 agent_runs 断链率虚高 87.5%，实为统计口径问题——正常闲聊无工具（COMPLETED 路径）被计入断链。②agent_runs 表新增 end_reason 列（DDL+旧库 ALTER 自动迁移，NOT NULL DEFAULT 空串）+ upsertRun 第 12 参数透传。③AgentRunTracker.RunState 增 endReason 字段 + persist 透传 + 新增 finishWithReason() 便捷方法。④QQ/微信双侧 v2 收尾从 onEvent 回调捕获 RunEnd.reason（AgentRunner.run() 返回 String 不带 reason，只能从事件流捕获），空值兜底 COMPLETED。⑤统计口径修正：真断链=end_reason NOT IN (COMPLETED)；正常闲聊/用户主动停止不再计入。⑥v2 灰度 9 条样本复核：8 条为正常闲聊回复，真实断链率 0%。"),
                                Triple("v1.285", "测速目标全生命周期 + 模型类型标记", "①新增工具通道 supportsTool：models 表加 supports_tool 列+旧库迁移，测速用 tools 探针（必调函数 get_time + tool_choice=auto）真实判定，非 2xx 判不通。②ChBit.TOOL=16，通道数=bitCount，测速排行/首页/机器人三处口径统一。③测速排行新增「类型」列（文本/图片/语音/视频/工具，绿=实测通过 红=声明不支持 灰=未测），模态列加 🛠。④测速排行行内 CRUD：测速/编辑/删除，顶部「➕添加测速目标」弹窗。⑤新增 POST /api/speedtest/targets（模型不存在自动入库再测=测速后自动添加该模型），/api/speedtest/one 支持 autoAdd。⑥speedtest_rank 工具输出带类型标记，机器人/智能体可直接答「哪些模型支持工具调用」。⑦新增 docs/测速排行与模型类型指南.md，DEV_GUIDE 同步。"),
                                Triple("v1.276", "测速失败可见原因 + 推理模型不再误判", "①根因一：推理型模型（R1 类，如 sensenova）响应体只有 reasoning/reasoning_content 字段、没有 content，measureModel 与 parseDelta 只取 content 得到空串 → 一律判测速失败。已改为 content → reasoning_content → reasoning 逐级回退（非流式与流式同步）。②根因二：上游直接拒绝（如 OpenRouter 香港 IP 403「not available in your region」）时只显示笼统失败。新增 ModelHealth.failReason + classifyFailReason，识别地域限制/鉴权失败/余额不足/无权访问/模型不存在/限流/上游异常，写进缓存与接口。③前端三处同步展示人话原因：首页排行榜徽章、测速页状态列（含刷新后 lastFailReason）、批量/单模型测速结果与详情 title。④顺带补 /api/status healthCache 缺失的 channelCount/channelMask 字段。"),
                Triple("v1.275", "重启不丢状态", "修复重启后测速排行显示自相矛盾（有通道图标却标未测速）：内存健康缓存为空时 lastHealthy/耗时/通道数全部回落落库历史，首页与测速页永久一致。"),
                Triple("v1.274", "实测通道落库", "修复 speed_history 表无 channel_mask 列导致测速排行重启后丢失通道图标；新增字段+DDL+迁移+写入+读取，测速页与首页通道展示永久一致。"),
                Triple("v1.273", "多模态通道真探针：测速/首页统一显示「真测通的」通道图标", "①根因：probeModality 的音频/视频探测是假的——直接返回 model.supportsAudio/supportsVideo 能力声明值，只有 vision 有真实 PNG 探针；且 refreshHealthCache 只在文本失败时才补测多模态，文本通了通道数恒为 1，用户永远看不到多模态实测结果。②重写 probeModality 为三模态真实探针：vision 用 1x1 PNG、audio 用 60ms 静音 WAV(input_audio)、video 用 1 帧极简 MP4(video_url)，全部内联 base64、max_tokens=8、零外部依赖零磁盘IO；非 2xx/网络异常一律判不通（宁严勿虚报）。③ModelHealth 新增 channelMask 位掩码(1文/2图/4音/8视)+hasChannel，healthCacheSnapshot 输出 channelMask/channelCount。④refreshHealthCache 与 speedTestOneModel 改为多模态全量实测（声明支持即真测），通道数=Integer.bitCount(mask)。⑤前端：测速排行模态列改按实测 mask 三态渲染（绿=实测通过/红=声明支持但上游不接受/灰=未声明未测），首页模型排行榜新增「实测通道」列与测速页完全同步。"),
Triple("v1.272", "上下文预算压缩引擎：修「长文撑爆 context_length 导致机器人突然不回」", "①根因：QQ/微信多轮历史只按条数裁剪（QQ HISTORY_MAX=10→20 条；微信硬编码 20 条），不看 token 数量，用户贴长文（代码/日志）时轻易突破几万 token 撑爆上下文窗口，表现为机器人不回或回空。②新增 sandbox/ContextCompressor.kt：本地 token 估算（CJK 1 字≈1 token、其余 4 字符≈1 token，偏保守）+ 6000 token 预算触发 + 保留最近 6 条原文、更早消息本地结构化拼接摘要以 system 插回开头，全程纯本地零 token 成本。③接入 QQ 群聊/私聊、微信单聊 askModel 历史快照点，条数上限与 token 预算双重裁剪，压缩摘要持久化 memory_summaries 表（qq_group/wx_c2c 分 tag）。④防退化：旧摘要再压缩原样继承，不层层嵌套。"),
Triple("v1.271", "context_window 根因修复：同步模型时写入上游真实上下文窗口（修「668 个模型全被 4096 占位值污染」）", "①根因定位：syncProviderModels 里 addModel 未传 contextWindow，AiModel.contextWindow 默认值 4096 生效，新同步的模型一律被写成 4096。此前唯一填了真实值 100,000,000 的 deepseek-ai/deepseek-v4.1-flash 处于停用状态，其余 668 个模型全是占位值，长对话被硬截断、模型不断丢上文。②修复：同步时从上游 /v1/models 响应里提取真实窗口，兼容 OpenAI 的 context_window / context_length / max_context_length / max_tokens 四种字段名；上游未返回任何窗口字段时才兜底 4096。③影响范围：仅影响新同步的模型（getModelByKey 判重只拦新增，不更新已存在模型）；已存在的 668 个模型需在下次同步时由判重逻辑决定是否更新，或手动触发全量同步。"),
Triple("v1.270", "测速通道判定落地：真实通道数 + 通道级自动启停", "①通道数改为真实实测值：文本/图片/语音/视频各算一个通道，只统计真正测通的，测速失败不再虚报 N 通道（原先 1+能力声明硬算，导致失败也显示通道）。②自动启用条件改按通道判定：任一通道通 且 当前停用 → 自动启用；全通道不通且连续 2 次才自动停用（防误杀）。③healthCache 新增 channelCount 字段，测速页/首页排行刷新后仍能显示真实通过的通道数。"),
Triple("v1.261", "空承诺不上屏：只说“我继续查”不再发到群里", "①流式思考过滤：单独的“我继续查/我看看/正经给你查”等空承诺不再作为💭消息推送；②v1.260 最终结果必达逻辑保留：真实工具结果一定进入最终答复，不再出现查完了却什么都不说。"),
Triple("v1.260", "工具结果必达：不再让用户只看到一句“我继续查”", "①最终答复强制包含真实工具返回：只问时间但答复里没有时间数字时，直接用真实结果作为答复，不再出现“正经给你查”后什么都没有。②工具结果拿到后不再诱导模型道歉/继续：已执行真实工具且已有结果时，直接交付并结束，禁止“我刚才没真干活/光背规则了”这类自我检讨。③移除硬编码空过程消息“好的，我继续查…”：进程消息只在有真实动作时发。④最终答复提示词明确：过程消息用户可能没看到，必须把时间/数字/状态/名单写进答复；失败必须如实说失败。"),
Triple("v1.259", "QQ 真执行闭环与强制池防误清", "①工具结果不再被模型话术覆盖：模型回复只更新动作，实时沙盒结果列保留真实工具返回，避免把 failover_add 的失败当成成功。②工具失败如实播报：结果以 ❌/⚠️/⛔ 或含失败词时，QQ 推送改为「❌ 工具失败」，并按失败内容收尾，禁止把失败说成完成。③清空强制池必须二次确认：failover_clear / gateway_forced_pool(action=clear) 没有 confirm=true 一律拒绝，清空前自动备份到 forced_pool_backup，模型不能自作主张全清。④failover_add 逐 key 校验：无效或不存在的 key 明确回显「未加入」原因，并给出可用 key 示例，不再静默丢弃后宣布成功。⑤入站重复留档修复：同一条群消息不再在分支和主路径各记一条，消息记录只落一次。⑥最终答复兜底：工具已执行但回复仍是「我看看/我来查」时，改用真实工具摘要；工具失败且回复不提失败时，强制如实交付失败原因。"),
Triple("v1.258", "实时沙盒状态与计时修复", "①已完成计时冻结：实时沙盒面板对已完成/异常/被替换的任务，用时按结束时间固定，不再跟着当前时间一直涨；运行中才显示已跑。②超时清理落库：90 秒无进展被标记结束时同步更新时间并持久化，状态从运行中切为已完成，不再残留假运行。③新任务替换旧任务时给旧运行标注「被新任务替换」并立即落库，避免同一用户出现多条运行中。④保留 v1.257 的真实结果兜底、强制池工具与进度可见。"),Triple("v1.257", "修复长任务只回计划、强制池工具臆造与反馈隐藏", "①只回计划不交付：工具已真实执行但最终答复仍是「我先查/我来看看」时，自动改用真实工具结果摘要交付，避免用户只看到一句计划后以为卡住。②强制池工具对齐：新增 failover_add / failover_clear 两个真实工具，模型不再臆造 failover_xxx 名字；提示词明确只允许 gateway_forced_pool / failover_add / failover_clear。③过程反馈默认可见：QQ 进度默认从 quiet 改为 verbose，工具执行「🔧 正在… / ✅ 完成」实时可见，不再只看到思考后长时间没动静。④保留上版 900 秒长任务、20 秒心跳、入站与过程消息去重。"),Triple("v1.256", "QQ/微信智能体执行纪律与响应稳定性升级", "①执行纪律：任务型请求第一轮就真实调用工具，禁止只描述计划、禁止反复问「要不要」；禁止装饰性思考前缀与空话，进度只同步正在执行的具体动作。②过程消息去重：同一目标 15 秒内重复/近似进度只发一次，修思考连发与重连重复投递。③思考推送不再截半句：最长 120 字、尽量完整，去掉重复表情前缀。④入站幂等增加内容层：同一用户 5 秒内重复同一句只处理一次，修 QQ 双事件导致的两遍执行。⑤长任务上限放宽：QQ/微信单次运行 300s→900s、轮数 20→30，心跳 60s→20s，长任务不再中途被砍，持续反馈还在处理。⑥保留并整合测速排行与故障切换查询/控制接口及后台故障切换卡。"),
Triple("v1.254", "定时播报直发 QQ 群 / 微信联系人", "①渠道定时推送的目标从「Webhook 渠道」扩展到 QQ 群、微信联系人：同一条 cron 计划可选推到 QQ 群（填 group openid）或微信（填用户 openid），不用再绕外部 Webhook。②QQ 走 QqBotManager 主动发群消息（复用已启用机器人，成功/失败回传真实结果），微信走 WeixinBotManager 主动发消息并校验机器人在线。③QQ/微信目标失败会回显具体原因（群 openid 不对/机器人未启用/离线），日志与「立即推」都能看到。④计划列表显示目标类型与 ID，后台弹窗新增目标选择器，选 QQ/微信自动展开 ID 输入框，默认仍是当前消息渠道。"),
Triple("v1.253", "插件市场升级：运势/抽签/骰子/时间支持 AI 工具调用", "①官方市场今日运势、抽签、摇骰子、时间助手四个插件升级到 1.1.0，manifest 开启 tool：模型可以直接把「帮我看下今天运势」「摇个骰子」当工具调用，不必用户恰好发指令。②插件管理列表对已开启工具化的插件显示「AI 工具」紫色徽章与工具名，一眼分清哪些能被模型主动调用。③市场索引同步版本与说明，后台「一键更新」可把旧版插件升到支持工具调用的版本。④工具参数保留可选（如运势可带星座），不填也能调用，降低模型调用门槛。"),
Triple("v1.252", "AI 定时播报：定时任务可让模型现写内容再推送", "①渠道定时推送支持「AI 生成内容」：只填提示词（如写一段今天的早安问候+天气提醒），到点先调模型生成成品文案再推到群里，固定文案与 AI 生成二选一，AI 优先生效。②AI 生成走网关自身模型路由（可在渠道页设置 channel_ai_model，不设就用第一个启用模型），max_tokens 800，提示词要求直接输出可发群的成品文案、不解释过程。③生成失败时不会发空消息，日志里记录失败原因；手动「立即推」同样支持 AI 生成，方便先看效果再定时。④后台计划列表用「AI 生成」徽章区分，一眼看出哪条是模型现写、哪条是固定文案。"),
Triple("v1.251", "渠道收发日志 + 多群一键群发", "①每条消息渠道自动记录收发日志：入站原文、AI/插件回复、定时推送、手动推送、测试消息全部留痕，含成功/失败与平台回执，单渠道最多保留 2000 条自动滚动清理。②后台「日志」弹窗按时间倒序查看收/发/定时三类记录，失败原因直接显示，不用再靠猜。③「📢 群发」支持勾选多个渠道一次发送同一条消息，不勾即全部渠道；返回逐渠道成功/失败明细与汇总。④群发与单发都写日志，定时器推送同样入账，排障时能直接定位是哪一步断的。"),
Triple("v1.250", "插件工具化：插件可被 AI 当工具直接调用", "①插件 manifest 新增 tool / toolName / toolDesc / toolParams：开启后插件自动出现在模型能力清单里，模型按「[[沙盒:工具名(参数=值)]]」直接调用，不再只靠关键词碰运气。②工具清单每次请求动态拼（内置能力 + 已启用插件工具），插件热重载后立即生效，不用重启。③插件工具复用原有 action：reply 直接返回渲染后的文本（支持 {user}/{args} 变量），webhook 走外部工作流并把回复带回给模型，cooldown 照常生效。④新增 GET /api/plugins/tools（OpenAI 风格工具 schema）与 POST /api/plugins/invoke（管理员调试/外部 Agent 直接调用），第三方平台也能把网关插件当工具用。"),
Triple("v1.249", "知识库语义检索可视化配置：指定模型 + 一键重建向量", "①知识库详情新增语义检索状态条：直接显示当前用的是哪个 embedding 模型、是手动指定还是自动识别；没找到模型时明确提示仍走关键词检索。②「⚙️ 语义检索」弹窗可手动指定 embedding 模型（列出全部已启用模型，含自动识别选项），保存即写入 kb_embedding_model，无需重启。③「重建向量」一键按当前模型重算整个知识库的向量缓存，切换模型后不会出现旧缓存混用。④重建走批量 16 条 /embeddings，失败时回显「服务商不支持或返回为空」，不会默默清空向量。"),
Triple("v1.248", "渠道定时推送：cron 到点自动发飞书/钉钉/Slack/Discord", "①消息渠道新增定时推送：标准 5 字段 cron（分 时 日 月 周），到点自动把内容推到渠道，支持每天早报、晚安问候、每周周报、每月账单提醒。②一条渠道可挂多条计划，各自独立开关与下次触发时间；计划名/内容支持 {date} {time} {channel} {name} 变量。③常驻调度协程每 20 秒检查一次，重启后从当前时刻重算下次触发，不补发历史消息；同一分钟只触发一次防重复。④后台「定时」弹窗可查看全部计划、下次触发时间，支持新建、立即推送验证、删除；cron 写错直接回显示例，不会静默失败。⑤已本地实测：计划创建、立即推送到 Webhook、列表返回 nextRun 均正常。"),
Triple("v1.247", "多平台消息渠道：飞书 / 钉钉 / Slack / Discord / 自定义 Webhook", "①新增「消息渠道」模块，一套配置同时管出站推送与入站回调：飞书/钉钉走各自 text 结构，Slack/Discord 走 text/content，自定义 Webhook 原样传 text，出站统一点「测发送」验证连通。②入站地址 /api/channels/{id}/inbound?token=密钥，收到的消息先过插件（签到/指令直接回），没命中再交 AI 回复，回复自动推回该渠道，飞书/钉钉/Slack 的文本结构都能识别。③内置飞书事件订阅 URL 校验（GET/POST 带 challenge 自动回显），填回调地址即可通过校验。④后台渠道表展示类型、模式、入站地址一键复制，支持新建/编辑/删除/推送/测发送；密钥为空则不做 token 校验，方便内网自建。"),
Triple("v1.246", "知识库文件上传：PDF / DOCX 直接解析入库", "①后台知识库上传支持直接选文件，不再只能粘贴文本：PDF 用 PDFBox 抽取文字（按位置排序，多栏不乱序），DOCX 直接解包 word/document.xml 还原段落与表格，TXT/MD/CSV/JSON 原样读取。②上传走 JSON+Base64（≤25MB），解析后自动清洗空行、截断超长文本，再走原有 500 字分块与向量化流程。③旧版 .doc 给出明确提示「请另存为 .docx」，扫描版 PDF 提示「请先 OCR」，错误信息直接回显给上传者。④文档新增/删除/清空、知识库清空时同步清理 kb_vec 向量缓存，避免旧向量污染检索结果。⑤前端弹窗改为「选文件 + 可选标题 + 可粘贴文本」三合一，选中文件即显示大小与解析提示。"),
Triple("v1.245", "知识库语义检索（embedding + BM25 RRF 融合）", "①自动挑选 embedding 模型——配置了 kb_embedding_model 就用它，否则自动识别 modelId/显示名含 embed/bge/m3e/gte/text-embedding 的已启用模型，不改配置也能跑。②向量缓存表 kb_vec（kb_id+chunk_index+model 主键，vec 存逗号分隔向量），首次检索现算并落库，后续直接读缓存；文档/库清理时配套 clearKbVectors。③检索融合——BM25 与向量各取 top-2k，用 RRF（1/(60+rank)）合并排序，同义词/换说法也能召回，纯稀疏检索的关键词死板问题解决。④批量 16 条一次 /embeddings，连接 10s/读 30s，provider 不支持则自动退回 BM25 不影响原功能。"),
Triple("v1.244", "插件 webhook 动作：一句话把消息转发给 Dify / Coze / n8n / 自建工作流", "插件 action 新增 webhook：命中后 POST {text,user,group,nick,channel,plugin} 到配置的 webhookUrl（可带 Bearer webhookToken），响应自动兼容 {answer}/{reply}/{content}/{text}/data.answer/纯文本，超时 8s 连接 30s 读；失败返回明确提示不吞消息。实测外部 mock 工作流返回『你好，这是外部工作流的回复』链路通。这样不用改代码就能把第三方 Agent（Dify/Coze/百炼应用/n8n）挂到 QQ/微信群里当插件用。"),
Triple("v1.243", "插件市场扩到 12 个开箱插件 + 随机回复池 + 随机数变量 + 后台强制不走缓存", "①新增 8 个零依赖插件：今日运势、抽签、摇骰子（{random:1-6}）、早安问候、晚安问候、群规、冷笑话、功能菜单，市场从 4 个变 12 个。②插件 manifest 支持 replies 随机回复池，同一句触发每次不同答案，不再死板。③变量模板新增 {random:a-b} 随机整数，骰子/抽奖类插件不用写代码。④后台 / /admin /login /app 全部加 Cache-Control: no-store，改版后浏览器不会再拿旧 JS（这次『线上没更新』的体感根因之一）。"),
Triple("v1.242", "服务商官方预设扩到 22 家（Gemini/Groq/Mistral/Together/Fireworks/DeepInfra/星火/阶跃/百川/零一万物）", "在原有 12 家基础上补齐主流官方 OpenAI 兼容入口：Google Gemini（v1beta/openai）、Groq、Mistral AI、Together AI、Fireworks AI、DeepInfra、讯飞星火、阶跃星辰、百川智能、零一万物；选中即自动填名称/BaseURL/ChatPath，配合「测连通」一键验 Key。各家路径不一致的（如智谱 /api/paas/v4、百炼 compatible-mode/v1、火山 /api/v3、Gemini /v1beta/openai）已按官方文档填好。"),
Triple("v1.241", "服务商「测连通」一键探测（地址+Key 是否可用）", "服务商列表每行新增「测连通」：后端 POST /api/providers/{id}/probe 自动把 chatPath 推成 /models（兼容 /v1/chat/completions、/api/paas/v4/chat/completions 等各家路径），带 Bearer Key 请求，10 秒超时，返回 HTTP 码、可用模型数量、耗时；前端 toast 秒回成功/失败原因。不用真跑对话、不烧 token，加服务商后第一时间知道 Key 和地址对不对。"),
Triple("v1.240", "插件市场卡片化 + 一键安装/更新 + 插件试触发调试", "①市场不再弹 prompt 粘地址——后台直接卡片列表：名称/版本/本地版本/描述/可安装·可更新·已最新三态徽章，顶部搜索过滤。②一键安装/更新全部——统计可安装+可更新数量，逐个安装并自动刷新。③插件试触发——「🧪 试触发」输入任意一句话，返回命中哪个插件、回复什么（变量已渲染），不真的发群，调参不怕打扰人。④新增结构化接口 GET /api/plugins/market/list（默认 jsdelivr 镜像源），市场数据不再靠解析中文文本行。⑤市场源统一 jsdelivr（raw.githubusercontent 有 CDN 缓存，更新后几分钟仍读旧索引，实测踩坑）。"),
Triple("v1.239", "插件引擎升级：指令集/多匹配模式/冷却/优先级/变量模板 + 插件调试接口 + 官方市场四件套", "①指令集 commands——插件可声明「签到」「/签到」「查询 参数」，等值或「指令+空格参数」命中，参数可注入回复。②匹配模式 match——contains（默认）/exact/prefix/regex 四种，触发词更可控。③冷却 cooldown——按「插件+用户」计时，签到每小时/每天限一次不再刷屏。④优先级 priority——数值大的插件先匹配，避免通用关键词抢答。⑤变量模板——回复内容支持 {nick} {user} {group} {args} {time} {date} {plugin} {channel} 运行时替换，插件能说人话。⑥插件调试接口 POST /api/plugins/test——后台可直接模拟一条消息看哪个插件命中、回复什么，不用真发群。⑦官方市场升级——签到助手 1.0.2（exact+冷却6小时+昵称时间）、摸鱼提醒 1.0.1、夸夸机 1.0.1、新增「时间助手」演示变量；插件页展示指令列与匹配说明。⑧插件目录文案改为 /data/qitong/plugins（持久化）。"),
Triple("v1.238", "【紧急】后台整页 JS 崩溃修复（单引号截断）", "v1.236 给模型编辑框加的三个快捷键按钮 onclick=\"$('mdPrice').value=-1;\" 写在外层单引号 JS 字符串里，内层单引号把字符串截断，整个后台 inline script 语法错误 → 页面能开但所有按钮/菜单全失效（控制台 SyntaxError: Unexpected identifier 'mdPrice'）。QQ/微信人格按钮 setPersona('qbPrompt',...) 同样踩坑。修复：内层单引号统一改 HTML 实体 &#39;（浏览器解码后执行），并新增 tools/check_admin_js.py：起本地实例抓 /admin 提取 inline JS 跑 node --check，作为发版前必过检查，防止同类问题再上线。"),
Triple("v1.237", "插件持久化修复（重启不丢）+ 后台登录500兜底 + 版本号统一", "①插件重启全丢根治——PluginManager.pluginRoot 原来固定取 user.dir/plugins（容器内 /app/plugins，不在持久化卷），每次 docker restart 安装的插件全部消失（线上实测扫描 0 个）；改为优先 PLUGIN_DIR、其次跟随 DB_PATH 同级的 plugins（容器即 /data/qitong/plugins，随数据卷持久化）、最后才退 ./plugins。②后台登录500兜底——AuthManager.login/loginWithTotp 的 BCrypt.checkpw 遇到旧格式/损坏密码哈希会抛异常直接 500（后台登录报错却查不到原因），统一 try/catch 返回『用户名或密码错误』。③版本号统一 1.237——Models/WebUi/Main 三处 health 版本字符串与 UA 同步，不再出现后台已是新版但 /health 还显示 1.231。"),
Triple("v1.236", "插件真能用（QQ/微信钩子+中文目录+URL安装+官方市场）+ 模型-1永久免费显示 + 服务商官方预设 + 人格模板", "①插件钩子原来只接 Telegram（PluginManager.onMessage 仅 TgBotManager 调用），QQ/微信入口从不触发——已在 QQ dispatch、微信 handleMessage 入站幂等后接入，命中直接回复/IGNORE 静默。②中文插件名被 sanitizeName 压成下划线互相覆盖（签到助手/夸夸机都变 ___，装3个只剩2个）——正则保留中文。③新增「从 URL 安装」粘贴 GitHub 仓库地址自动转 archive zip 并拍平 repo-main/ 目录。④自建官方插件市场 market/plugins.json + 签到/摸鱼/夸夸三个开箱插件，默认市场地址从 AstrBot 不存在的 plugins.json 改到本站。⑤模型单价 -1 列表原显示『默认价』误导——改绿色徽章永久免费 + 编辑弹窗三个快捷键（永久免费/-1、默认价/0、1元每M）。⑥服务商弹窗加 12 家官方预设一键填（DeepSeek/智谱/Kimi/百炼/硅基流动/火山/MiniMax/千帆/混元/OpenRouter/OpenAI/Ollama）。⑦QQ/微信设置页各加 5 个人格模板一键套用。"),
Triple("v1.231", "测速自动启停修复 + 测速排行保留上次状况 + 模型页测速按钮移除", "①开关失效根因修复——boolOf 只认 isString，前端传 JSON 布尔 true 落到 else 永远 false，统一改用 JsonPrimitive.content 判断（true 的 content=字符串 true），autoClose/autoEnable 真正生效。②停用模型进测速队列——getSpeedTestModels 改用 getModels() 全量（原来只列启用，autoEnable 永远没机会启用停用模型）；speedTestOneModel 对停用模型也只要求服务商启用就真测。③测速排行保留上次状况——getSpeedTestModels 带 healthCache 上次结果（lastHealthy/lastTtftMs/lastTps/lastTotalMs/lastCheckTime），前端 loadSpeedModels 直接渲染上次正常/失败+指标，不再一律待测速。④模型页移除「自动全部测速」按钮+「自动关闭失败模型」复选框+runBatchSpeedTest/pollMdProgress 及相关 DOM 引用，批量测速统一到「测速排行」页（含自动启停开关），模型页保留每行健康展示。"),
Triple("v1.230", "六问题大修：试用超时兜底/终端文件管理器假空/每次问答自动查记忆/单价-1=永久免费/测速自动启停/Key默认隐藏", "①模型试用卡死——tryModel 加 20s AbortController 超时兜底，不再无限『正在请求模型』，超时明确提示模型可能未启用/服务商不可用（AdminJs2）。②终端文件管理器假空根治——后端 listDir 区分『无权限(listFiles=null)』返回明确错误，不再当空目录；前端 fmLoad 识别『（空目录）/path』整行直接展示不渲染成可点击文件（TerminalManager+AdminJs5）。③每次问答自动查记忆——QQ/微信两侧加关键词实时检索注入：绑定账号 searchMemories，未绑定 QQ 走 searchQqBrainMemories(tag 场景隔离)/微信走 searchWxBrainMemories(多bot隔离)，命中注入【相关回忆】（QqBotManager+WeixinBotManager+Database）。④模型单价 -1=永久免费——GatewayProxy 4处价格逻辑支持 price==-1 视为免费（请求价/成本价/免费过滤/计费豁免），前端编辑模型页提示更新。⑤测速自动启停——测速排行页加『测速失败自动停用』『测速可用自动启用』两个独立选项（localStorage 持久化），后端 speedTestOneModel 加 autoClose/autoEnable 参数、/api/speedtest/start 解析传入（AdminJs2+AdminApi+Main）。⑥Key 默认隐藏防截屏泄露——maskKey()/toggleKeyShow() 列表只显 sk-****末尾4位，点击虚线边框展开完整 key，复制按钮保留（AdminJs3）。"),
Triple("v1.229", "流式引擎架构升级（学 AstrBot：stream=true 边想边说边干活）", "①统一流式引擎 StreamChatEngine.kt——SSE 流式读、完整句切分、行动词过滤、工具标签出现即停推、reasoning 仅后台参考；QQ/微信/公众号三端模型首调全部切换流式（chatLoopback 签名加 openid/pSend 对齐）。②AI 边想边说——含行动词的完整句实时推💭（『好的我来帮你看一下』边读边推），进入工具标签段自动停推不刷屏；纯闲聊无行动词不推💭只回最终答案。③reasoning_content（R1 推理链）仅内部参考不直接推给用户（防冗长自语刷屏）。"),
Triple("v1.218", "插件市场前端入口（🏪按钮 + openPluginMarket/renderMarketList/installFromMarket 三函数）", "后台插件管理页 action-bar 新增「🏪 插件市场」按钮：openPluginMarket() 用 prompt 填索引地址（install:false 预览不安装）→ renderMarketList() 按行展示 🆕新增/⬆️升级/✅已装 状态，可装项给「安装」按钮 → installFromMarket(url,name) 调 install:true 真安装后 toast+刷新列表；默认地址占位预填不发起请求；仅改 AdminJs10.kt 一处。"),
Triple("v1.217", "插件市场在线拉取真实现（marketPull）+ 插件运行时隔离（守护线程池+真超时取消）", "①marketPull(url, install)——拉 JSON 索引（{plugins:[...]} 或顶层数组两种格式）比对本地插件版本输出 新增/升级/已装 状态，install=true 走 installFromEntry 下载 zip→解压→校验 plugin.json→失败 deleteRecursively 回滚→成功 scanAll 热重载；sanitizeName 正则过滤防路径穿越；后端路由 Main.kt POST /api/plugins/market（admin 鉴权）。②插件运行时隔离——守护线程池 pluginExecutor（daemon，主进程退得出）+ pluginTimeoutMs=5000L 超时控制，invokePluginAction 用 fut.get(timeout) 超时 fut.cancel(true) 真中断，ExecutionException 上抛 cause；onMessage runCatching 包裹，单插件失败打印 插件id/异常类/耗时/原因 后 continue，不再拖垮整轮消息分发。③踩坑自填——备份 .kt 误落 src/ 导致 Gradle 类重复声明 Redeclaration 编译 FAILED，5 个残留备份移入项目根 backup/ 后 PASS；DEV_GUIDE 写入备份位置硬性规范。"),
Triple("v1.216", "子Agent/MP关键词/知识库页面 加载中加载不完 根治（JS .take() 误用）", "根因：前端 JS 误用 Kotlin 的 .take(N)（如 t.taskDesc.take(50)），JS String 无 take 方法，列表非空渲染抛 TypeError 页面卡死加载中（子Agent页空列表走暂无分支不崩，一有任务就崩）。修复：AdminJs1.kt 全局补 String.prototype.take polyfill（一处生效覆盖子Agent/MP关键词/知识库 3 处），同时修复 esc() 引号实体（&quot; 被编辑工具误伤）。验证：前端注入 polyfill=1、esc 实体正常、容器 healthy、QQ READY。"),
Triple("v1.208", "QQ「问了回答了然后没了」根治（被动回复业务失败自动降级主动消息）", "①根因实锤——用户用「綦小桐 xxx」唤醒前缀提问（非@全量消息）最终回复带 msg_id 走被动回复，QQ 官方对非@消息的被动回复返回 HTTP 200+业务错误码（旧代码只看 HTTP 状态误判成功），回复生成了但用户永远收不到（消息记录中心只有 in 无 out）。②源头修复——非@消息（GROUP_MESSAGE_CREATE 全量/唤醒前缀触发）回复一律走主动消息（不挂 msg_id），只有真@消息(GROUP_AT_MESSAGE_CREATE)才用被动回复（passiveAllowed=msg.isAt 传入 dispatch，smartSend 的 usePassive=isFinal&&passiveAllowed，handleGroup send lambda的 sendMsgId 同规则）。③兜底修复——QqApiClient.groupRaw 解析 body 业务错误码（11205/11252/11260/11262/11272/4003/4004，HTTP 200 但 body 带错）映射为 422，sendGroupMessage 遇 422/400 自动降级主动消息（去 msg_id）重发一遍，绝不再无声丢消息。④注入@提问者——主动消息带 <@!提问者openid> 点名前缀仍能@到本人，配合 atAsker 开关。"),
 Triple("v1.207", "群聊回复自动@提问者本人（丢给在问的人）+ 自然分段讲话", "①群聊回复@提问者——QQ 群里机器人所有最终回复自动带 `<@!提问者openid>` 前缀（点名丢给在问的人，像真人讲话），过程推送不@（防刷屏）；长回复分段时每段都带@，读者始终知道在回谁。②后台开关 atAsker——数据库 getPlatformSettings/defaultPlatformSettings/setPlatformSettings 三处加 atAsker 字段（默认 true），Main.kt /api/platform/settings POST 解析，前端 AdminJs10 机器人设置页 QQ 卡片新增「群聊回复自动@提问者本人」开关，沙盒 platform_settings_get 展示/platform_settings_set 支持 atAsker 遥控（智能体一句话「把QQ回复@本人关掉」）。③自然分段——接续 v1.206 的 1800 字分段能力，最终回复按段推送不丢字。④私聊不受影响（私聊无需@）。实现：QqBotManager handleGroup send 与 smartSend 两处注入 at 前缀。"),
 Triple("v1.206", "隐藏步骤语义重构（思考不隐藏只藏工具细节）+ QQ发信加固 + 万能表情包", "①隐藏步骤语义重构（QQ/微信同步）——发「隐藏步骤」后只隐藏工具调用细节（🔧正在执行/💭调用/✅完成），思考内容（💭思考中/⏳处理中）与执行进度照常推送，最终答案必达；「显示步骤」全量推送（思考+工具细节都有）。不再出现跑一半停掉/执行了但没答案。②过程推送预算根治——原工具细节预算 5 条太紧，长任务 6~14 轮工具调用全部被静默（日志实锤预算已耗尽 14/5）→ 预算提到 20 条且只约束工具细节，思考/进度/最终回复永不被吞。③QQ 发信三重加固——群/私聊发送 401（AccessToken失效）改二次强制刷新+退避重试（原一次刷新缓存竞态仍失败），重试失败不静默。④万能表情包——群里发「表情包」「表情包 点赞/大笑/加油/666/比心」→ 内置 35+ 表情包池按关键词发 QQ 官方 [face:N] 表情组合；新增沙盒函数 send_sticker 智能体可自主发（user/modify）；私聊/微信/公众号渠道同样可用。⑤QQ 富媒体接口预备——QqApiClient 新增发群图片（msg_type=1 富媒体）与群消息表态（reaction 官方表情点赞）接口，供后续图床/素材对接。"),
 Triple("v1.205", "后台 UI 修复（黑名单/白名单输入框 JS 引号嵌套错误导致整页崩溃）", "修复 v1.204 引入的 AdminJs10.kt 黑名单/白名单输入框 id 属性单引号提前闭合（`id=\"bs_'+ch+'_bl' value=\"...\"` 应为 `id=\"bs_'+ch+'_bl\" value=\"...\"`）导致 JS 语法错误、后台页面白屏/功能不可用；python3 scripts/check_adminjs.py 全量 JS 语法校验通过后重新编译部署。"),
 Triple("v1.204", "Telegram 平台适配器（多平台架构第一站）+ 消息管道钩子", "P1-3 多平台适配器 Telegram 先行（对齐主流智能体平台多平台架构，自研实现）：①TgBotManager——Bot Token 长轮询收消息（getUpdates timeout=50s 长轮询，update_id 游标续传防重复）→ 调网关 AI（loopback /v1/chat/completions）→ sendMessage 回复；②后台配置——POST /api/tg/bot 保存 botToken（存 gateway_config tg_bots，逗号分隔多号），GET /api/tg/status 查运行状态；③启动——Main.kt 启动时 startAll 自动拉起已配置的号（无配置不启动，安全默认）；④插件钩子——Telegram 消息也走 PluginManager.onMessage（命中插件直接回复）；⑤消息记录——收发都写 platform_messages（channel=tg）；⑥多平台架构验证——新增平台=写一个适配器+后台配 token，主逻辑不动（QQ/微信/公众号/TG 四通道）。"),
Triple("v1.203", "插件系统（目录扫描·manifest·热重载·on_message钩子·市场预留）", "P0-3 Star 插件框架轻量移植（自研实现）：①插件目录规范——plugins/{插件名}/plugin.json（name/version/desc/author/enabled/triggers/action/content），PluginManager 启动时扫描加载；②热重载——改 plugin.json 后 POST /api/plugins/reload 立即生效无需重启进程；③on_message 钩子——命中 triggers 关键词时按 action 处理：reply=固定回复/ignore=忽略（\u0000IGNORE\u0000 标记上层不回复）/ai=放行走 AI，QQ 群消息入口已接入（命中插件直接回复秒回，插件日志入 qq_logs type=plugin）；④启用/停用开关——POST /api/plugins/toggle 持久化写回 manifest；⑤卸载——POST /api/plugins/remove 删除目录；⑥插件市场——POST /api/plugins/market 接口预留（在线仓库对接后续）；⑦API 全套——GET /api/plugins 列表、reload/toggle/remove/market；⑧启动日志输出「插件系统就绪：扫描 N 个插件」。插件管理模式：后台直接放 plugins/ 目录即可，无需编译。"),
Triple("v1.202", "设置体系补全3项（引用回复开关·黑白名单·冷却参数化）+ QQ 群过滤", "P0-2 剩余设置补齐（对齐一流智能体平台）：①引用回复开关 quoteReply——默认开=被引用/回复时触发；关=引用不触发；②黑白名单——blacklist 逗号分隔（关键词或 openid 命中直接忽略不回复）、whitelist 逗号分隔（非空时仅白名单成员/关键词可触发），QQ 群消息入口真实拦截；③冷却参数化 joinCooldownSec——群聊插话冷却秒数从写死 20 秒改为后台可配（0-600），replyFreqLimit 预留每分钟回复上限；④四层全打通——DB platform_settings 加 5 字段、API POST 全解析、沙盒 platform_settings_get 展示/platform_settings_set 支持 blacklist/whitelist/joinCooldownSec/replyFreqLimit 遥控（智能体一句话「把广告加进黑名单」）、后台机器人设置页新增引用回复开关+黑白名单输入框+插话冷却输入；⑤QQ handleGroup 接入黑白名单过滤 + 冷却参数化，安全默认：黑名单空/白名单空/冷却 20 秒。"),
Triple("v1.201", "唤醒/回话设置体系（@必回开关·唤醒前缀·私聊开关·忽略自己）+ 对接全平台设置", "补齐机器人唤醒/回话完整设置体系（对齐一流智能体平台唤醒配置，自研实现）：①@回话开关——atReply 默认开=群聊@机器人必回；关=@也走插话决策，后台可配；②唤醒前缀——wakePrefix 如「小桐」，群里消息以它开头即使不@也触发（跳过插话冷却，被叫必回），实现「叫名字就应」；③私聊自动回复开关——c2cAuto 关=私聊不自动 AI 应答（绑定/管理指令仍可用），微信/QQ 双端生效；④忽略自己消息——ignoreSelf 防机器人自我循环（QQ/微信 handler 入口拦截）；⑤忽略@全体预留 ignoreAtAll、无权限提示开关 noPermReply（对齐 no_permission_reply 思路）；⑥设置四层全打通——DB platform_settings 加 6 个字段、API /api/platform/settings POST 全解析、沙盒 platform_settings_get 展示唤醒项/platform_settings_set 支持 atReply/wakePrefix/c2cAuto/ignoreSelf 遥控（一句话「把@必回关掉」「设置唤醒前缀小桐」）、后台机器人设置页三渠道卡片新增 4 个唤醒开关+唤醒前缀输入框；⑦QQ handleGroup 重构——ignoreSelf 入口拦截 + wakePrefix 命中直接参与 + atReply 关时@也进插话决策。"),
Triple("v1.200", "QQ 反复断登根治（invalid session 死循环 + 主动消息无权限防护）", "修复 QQ 机器人一直断登「好烦」的问题：①根因确诊——服务器日志 invalid session 265 次 vs READY 仅 3 次：AccessToken 被 QQ 提前吊销后，getAccessToken 换新失败时仍降级返回缓存里的死 token → identify 永远 INVALID_SESSION → 无限重连死循环；②修复——getAccessToken 换 token 失败/网络异常时不再降级死 token，直接清缓存返回 null（由上层走换取失败稍后重试分支）；token 缓存提升为静态伴生共享（QqApiClient companion object），QqGatewayClient 收到 op 9 invalid session 时立刻清共享缓存 + 断开旧连接 + 立即重连（下次 connect 换新 token），杜绝拿死 token 反复 identify；③主动消息 40034105 无权限防护——群聊自由插话（v1.199 全量消息）走主动消息有 QQ 官方配额限制，频繁插话会触发无权限；新增群插话冷却（同一群 20 秒只插一句）+ 参与概率节流，从源头避免烧配额；④保留 401 兜底（forceRefreshToken 改走静态共享缓存）。"),
Triple("v1.199", "QQ群聊自由插话（不@也接话，官方全量群消息通道）", "让 QQ 机器人在群里像真人一样自动参与讨论（自主式群聊参与能力）：①底层通道——QQ 官方机器人 API 支持 GROUP_MESSAGE_CREATE 全量群消息事件（机器人在开放平台开启「接收所有消息」后，群里每条消息不@也推送），QqGatewayClient 新增解析该事件，QqGroupMessage 数据类加 isAt 标志（@消息 vs 全量消息）与 memberName 昵称；②参与决策 shouldJoinGroupChat——非@消息按三级策略决定是否插话：提到机器人名字（小桐/綦桐/机器人/助手/AI 等）必回应；求助/提问意图（帮我/查一下/谁知道/怎么/如何/有没有/推荐/分析等 25+ 关键词）高概率参与；否则按概率（默认 8%）偶尔参与闲聊避免刷屏；③开关与配置——后台「机器人→机器人设置」QQ 卡片新增「群聊自动参与」开关 + 参与概率输入（1-100%），默认关（避免未开全量权限的机器人收到未知事件）；平台设置数据层/API/沙盒四件套同步加 groupJoin/groupJoinProb 字段，智能体可一句话「把QQ群聊自动参与打开」遥控；④@消息（GROUP_AT_MESSAGE_CREATE）必回不受影响，新群欢迎语仅@消息触发避免全量刷屏，消息记录中心照常留存全量消息；⑤参与插话时走完整沙盒 Agent 循环（自主调工具干活），并受平台 AI 开关与群级 ai_enabled 双重控制。"),
Triple("v1.198", "机器人说了就干（承诺闭环根治：「我帮你看一下」不再断链）", "根治机器人在群里说「我帮你看一下」「我这就去查」后没下文的断链问题：①根因——模型输出承诺话术（我帮你/我看一下/帮你查/稍等一下等）但没输出沙盒工具调用标签时，原逻辑引导2次失败后直接 break 把空承诺原样发给用户=任务根本没执行；②修复——QQ/微信 askModel 三处断链点全部接入承诺兜底：引导失败时检测到继续意图/承诺话术即派子Agent真执行用户原话（新增 SubAgentEngine.runSync 同步执行器 45s 必出结果），循环全走完仍未真执行且是纯承诺话术同样兜底，绝不放行空承诺当答案；③新增 isPromiseOnly 承诺话术检测（我帮你/我看一下/我这就去/帮你查/稍等/等我一下等20+前缀，排除含结果数字/链接/✅的真回复）+ promiseFallback 兜底（先推「我这就去处理」→派子Agent真执行→✅任务完成+完整结论必达）；④三处断链点覆盖：首次引导失败、二次引导失败、循环结束仍未执行工具。"),
Triple("v1.197", "机器人平台设置（QQ/微信/公众号三渠道 AI开关·消息记录·主动问候·欢迎语·模型·人设）+ 统一消息记录中心 + 智能体遥控", "把机器人平台配置体系拉到一流智能体平台水平（自研实现）：①机器人设置页——后台「机器人→机器人设置」新增三渠道独立设置面板：AI智能回答开关（关=机器人不 AI 应答，管理指令仍可用；QQ/微信/公众号三处消息入口全部真实生效）、消息记录开关、主动问候开关（关=心跳智能体不再对该渠道主动冒泡）、默认欢迎语/默认模型/默认人设（供后续按渠道兜底）。②统一消息记录中心——新增 platform_messages 表存 QQ/微信/公众号三渠道收发全量消息（方向 in/out、渠道、目标、模型），后台「消息记录」页可筛选渠道/查看内容/清空，超 8000 条自动滚动；QQ 群/QQ私聊/微信/公众号四处收发入口全部埋点。③智能体遥控——沙盒新增 platform_settings_get（查平台设置）/platform_settings_set（改开关，管理员）/platform_messages（查消息记录），一句话「把QQ的AI开关关掉」「查下微信最近消息」即可代改代查。④网关全接口远程可控原则再延伸：平台级配置同样纳入智能体按身份操作范围。"),
Triple("v1.196", "加载中永不消失根治 + 主动发消息工具（send_message_to_user）", "让后台/前端永不再卡「加载中」，让智能体能主动找用户说话：①加载态根治三连——api() 加 15 秒 fetch 超时（AbortController）并返回 timeout 标志，请求挂起不再让 promise 永不 resolve，「加载中」占位不再永远不消失；新增统一请求函数 apiL()（带加载态控制：请求中显示⏳ 加载中…、失败显示红色错误+重试按钮）；AdminJs10.kt 注入全局「加载中」守护（12 秒未响应自动替换为⚠️ 加载超时+刷新按钮，兜底所有页面）。②主动发消息沙盒工具 send_message_to_user——智能体可自主给用户/群主动推送消息（对标一流智能体平台 proactive message，自研实现）：参数 text=内容/target=目标/image=图片/file=文件；QQ 渠道支持 group:群号 与 user:openid 私聊（新增 QqBotManager.sendToUserC2C）；微信渠道调用 sendActiveGreet；公众号渠道调 MpPush 客服消息；权限 user/modify（用户只能发自己会话）。③全量外部项目名残留清零：历史注释里的外部开源项目名全部改写为自研描述（界面零外部来源名）。"),
Triple("v1.195", "多子Agent调度 + Cron定时AI Agent（subagent_run/subagent_result + ai:前缀）", "让智能体拥有分身干活能力，对标一流智能体平台多Agent架构：①多子Agent调度——沙盒新增 subagent_run（派发子任务：task=描述, model=模型, wait=1前台等结果 or 后台）/ subagent_result（查询结果）；子Agent独立上下文、最多8轮、可自主调沙盒工具真执行、线程池并发上限8个，干完出结论；结果存 subagent_tasks 表。②后台任务管理——管理页智能体→子Agent 查看所有子任务（状态/结果/删除，普通用户看自己的），API /api/subagent/tasks。③Cron定时AI Agent——计划任务内容新增 ai: 前缀（如 ai:查一下今天服务商健康并汇报），到点由心跳引擎调子Agent引擎真执行（配合已有 cron 表达式定时主动干活），扩展现有 cmd:/wf:/mail: 前缀。④心跳引擎 executeDueAction 扩展支持 AI 智能体执行。"),
Triple("v1.194", "知识库（RAG 检索增强：多库管理 + 文档分块 + BM25 检索 + 三渠道自动注入）", "上传文档让 AI 基于资料精准回答：①多知识库管理——后台「知识库」菜单可新建/编辑/删除多个知识库（公开/私有，owner 隔离），每库独立文档；②文档自动分块——粘贴 txt/md 内容自动按段落/句子边界递归分块（500字/块、80字重叠，中英混合识别），kb_docs/kb_chunks 表入库；③BM25 稀疏检索——自研词频+逆文档频率打分（无需 embedding 离线可用），searchKbAcross 支持多库跨库检索；④三渠道自动注入——内置聊天/QQ/微信用户提问时自动检索知识库（公开库+绑定账号自己的库），命中结果注入 System Prompt 让 AI 优先参考文档回答（kb_list/kb_search 沙盒工具可自主调用）；⑤管理页检索测试——知识库详情可直接输入检索词验证命中效果。"),
Triple("v1.193", "微信公众号接入（webhook 回调模式·多公众号·关键词回答+AI智能回答·步骤显示开关）", "新增公众号独立模块，与 QQ/微信机器人并行：①多公众号管理——mp_bots 表，每号独立 AppID/AppSecret/Token/EncodingAESKey/加密模式/AI模型/人设/欢迎语/默认回复/关键词开关；管理页「机器人→公众号」支持添加/编辑/删除/详情，列表直接展示每个号的 Webhook 回调地址（微信公众平台「服务器配置」填这个）。②关键词回答——mp_keywords 表每公众号独立规则：触发词（精确/包含/正则）→ 固定回复/AI智能回答/忽略，命中即 5 秒内被动回复秒回。③AI 智能回答——关键词未命中且 AI 开关开时走网关大模型（复用 qtai-sj 等，loopback 同 QQ/微信链路），每粉丝 openid 独立多轮上下文；先回「处理中」占位防 5s 超时，AI 结果通过客服消息异步推送（认证服务号；订阅号借用 48h 会话窗口）。④步骤显示开关——默认 quiet 不推过程，粉丝发「显示步骤」开启 verbose（AI 干活步骤实时推送），「隐藏步骤」关闭；开关按公众号绑定账号记忆。⑤粉丝 openid 可绑定网关账号（权限/余额/用量对齐 QQ/微信），公众号运行日志 mp_logs 全程记录。⑥URL 验签——GET /mp/webhook/{id} 用 sha1(token+ts+nonce) 完成公众平台配置校验。"),
Triple("v1.192", "价格表指定价格全局生效（0=免费公益）+ 消费分佣（下级返佣+模型归属分成）", "让模型定价真正全局可控、让代理真正能靠消费赚钱：①价格表指定模型价格全局生效——模型价格表里设置某个模型的输入价后，全平台所有用户调用该模型都按这个价计费；输入价填 0 = 该模型免费（公益），不再回落默认价；未设置价格的模型才按 模型单价 → 内置默认价 计费；免费模型不套计费规则、免费就是免费。②消费分佣双通道——①下级消费返上级：用户每次消费付费模型扣费成功后，他的邀请人（上级/代理）按自己的佣金比例自动获得返佣入账；②模型归属者分成：别人用了我添加的模型（私有模型 ownerId>0）时，模型添加者按自己的佣金比例自动获得分成入账。佣金实时进余额、记入 balance_log 返佣流水（个人中心余额账单可见，绿字+），个人中心展示累计佣金收益与佣金比例，管理员在用户管理里可编辑每个用户的佣金比例（默认10%）。③修复连带：余额不足的用户看可用模型时，价格表设为0的免费模型正确可见（原逻辑只看模型单价）。"),
Triple("v1.191", "说了不做根治（意图识别扩大 + 真执行才标完成）", "让智能体真正做到说了就做、不做不标完成：①意图识别大扩展——QQ/微信首次无标签分支从只认5个词扩展到30+做事动作词（抓取/爬取/打开网站/查看/查找/搜索/查询/读取/浏览/检查/确认一下/看看/重新/试一下/访问/拉取/获取/执行/跑一下/需要查/查一下/看下/我看/我试/我查/来弄/搞定等），模型说「我重新抓取一下页面内容」这类做事意图也识别并引导输出真标签继续执行，不再直接break返回空话；②真执行才标完成——QQ/微信全部收尾路径（closeBody/清洗/非沙盒/最终返回）的 finish 条件统一改为 executedCalls 判断：真执行过工具才标✅任务完成，只说了没动手标⏹已结束（本轮未执行真实工具），后台沙盒不再出现空话还标完成的假完成；③沙盒状态如实反映执行进度。"),
                                                                                                                                                                        Triple("v1.190", "后台实时沙盒状态完善（模型回复/任务完成实时刷新）", "面板不再一直等待模型回复：①模型回复实时上报——QQ/微信每次模型回复到达（含首次+多轮工具循环内）后台实时刷新为模型已回复内容摘要；②任务完成实时收尾——QQ/微信 Agent 循环跑完（全部收尾路径 closeBody/清洗/普通返回）后台立即标记任务完成，不再一直 running；③面板展示——复用 currentAction/toolResult 字段，等模型回复→模型已回复→任务完成全程实时可见。"),
            Triple("v1.189", "双模式智能体规约（闲聊自然陪聊 + 任务自主Agent，无缝切换人格不变）", "让网关智能体能像真人一样该聊就聊、该干就干：①最高优先级规则注入——作为 System Prompt 最前段，长对话也不会被冲刷，每轮先自检闲聊还是任务；②模式A日常陪聊——聊天/倾诉/唠嗑/生活话题保持人格自然回应，绝不调工具不列功能清单；③模式B Agent自主执行——修bug/写代码/网关配置/查余额/部署/排查/运维等任务自动 ReAct 循环（拆解→调真实工具→评估→收尾），完成任务但人格底色不变（口语化有温度不机械冰冷）；④专属场景——查余额调 user_balance 拿真实数值，机器人对接排查输出适配网关的修复方案。"),
            Triple("v1.188", "Agent 卡死根治（网络工具短超时 + 循环看门狗）", "让智能体像真 Agent 一样边想边干边讲、永不卡住：①根因1——web_search 每次 new OkHttpClient()（readTimeout=0 无限超时）、web_browse 用 UpstreamClient（60s 长连接），目标站挂起时线程永久阻塞，外层 withTimeout(35s) 取消不了同步阻塞 IO，Agent 循环等结果等不到卡死；新增 WebToolClient（connect 8s/read 15s/callTimeout 20s 不重试），web_search/web_browse/image_gen 全部改用它，任何网络工具 20s 内必返回配合 35s withTimeout 兜底；②根因2——QQ/微信 Agent 循环最多 20 轮但轮内可长时间阻塞，卡住就无限等；QQ/微信循环新增看门狗，单任务 90s 强制中断并提示任务处理超时已自动结束，配合后台面板 90s 无进展标记，哪里卡住都能兜底收尾。"),
            Triple("v1.187", "节点域名体系（自定义接入域名，首页隐藏IP优先显示节点）", "新增 node_domains 表 + /api/nodes CRUD：域名/端口（默认80无需填写，443/8443自动https）/国家/说明/启停/设为默认/删除/编辑；POST /api/nodes/auto-detect 一键把当前访问域名加入节点（首次安装引导：无节点时首页顶部提示添加绑定域名，支持自动获取或手动填写）；首页接入实例有节点时默认显示节点域名（隐藏IP），多个节点全部列出可复制，带☆默认/国家/说明/当前标记，无节点才显示IP兜底。"),
            Triple("v1.186", "QQ 私聊不回复 + QQ 不自然修复（AccessToken 401 自动刷新 + 收敛误触发）", "①QQ 私聊收不到回复根治：日志实锤私聊消息发送失败 HTTP 401 AccessToken无效或过期——模型正常处理结果已生成但发送时 Token 被官方吊销本地缓存仍认为有效（7200s 未到期），用户永远看不到回复；修复：私聊/群消息/卡片发送遇 401 自动强制刷新 AccessToken 并重试一次（forceRefreshToken 清缓存→换新 token→重新发送）。②QQ 不像人/总解释没真调工具根治：原 closeBody 收敛触发条件用 loopGuard>0（只要循环过就触发），但假调用引导（模型说正在调用却无标签→引导）也会+1 → 纯聊天被诱导总结已推送的工具结果却没结果→编出没真调任何工具式空转话痨；修复：改用 executedCalls（真执行过工具才触发收敛总结），完全对齐微信。"),
            Triple("v1.185", "进度模式一句话控制 + 智能体全量管理权限", "①进度模式——对 QQ/微信说「隐藏步骤/别发步骤/只回结果/简洁模式」开启简洁模式：干活过程不再推送只回最终结果；说「显示步骤/打开步骤/完整模式」恢复实时过程推送；按绑定用户存储 progress_mode，QQ/微信各自生效，msg语法兼容多种口语表达；②智能体管理权限补齐——沙盒新增 provider_sync（同步服务商模型，管理员）、model_hide/model_unhide（按当前用户隐藏/恢复模型，用户级），已注册 KNOWN_FNS/权限表/KNOWLEDGE_JSON 三处同步，qtai-sj 可直接自主调用，网关全部设置一句话搞定。"),
            Triple("v1.184", "管道 Stage 深化（限流/白名单 Stage 真正接管三渠道）", "统一编排层从骨架到真正生效：①新增 PipelineGate 管道预检——三渠道（内置聊天/QQ/微信）消息进入正式处理前统一过预检；②限流 Stage 真正生效——绑定用户按配额（QPS/每日/RPM/TPM）检查，管理员不限，之前限流只存在于管道骨架没接进实际链路，现在 QQ/微信/内置聊天四入口全部接入；③白名单 Stage 可配——pipeline_whitelist_enabled=true 时未绑定用户仅放行绑定类指令（默认关，不破坏未绑定可聊体验）；④零侵入——只加判断不改原流程，与现有 askModel/并发池完全兼容。"),
            Triple("v1.183", "记忆沉淀事件接入（MEMORY_SAVED 发布 → 首页系统动态）", "事件总线四项事件全部闭环：①三渠道统一发布——在记忆落库统一入口 addMemory 发布 memory.saved 事件（内置聊天/QQ/微信所有记忆沉淀全覆盖，一次接入），携带 userId/title/content/type/importance/source；②订阅→系统动态——高价值长期记忆（importance>=7，如 v1.177 个人信息）实时写入首页系统动态，记住用户一目了然；③可扩展——任意新增插件/记忆分析/用户画像订阅 memory.saved 即可联动；至此事件总线四项事件全部闭环：message.received/message.replied/tool.executed/memory.saved。"),
            Triple("v1.182", "工具执行事件接入（TOOL_EXECUTED 发布 → 首页系统动态实时可见）", "兑现事件总线完整价值：①三渠道统一发布——在沙盒统一执行入口 executeSuspend 发布 tool.executed 事件（内置聊天/QQ/微信所有工具执行全覆盖，一次接入），携带 fn/args/result/userId/channel；②订阅→系统动态——订阅事件并把重要工具执行（modify 类操作 + 失败/异常）写入首页系统动态实时可见，高频只读查询自动过滤不刷屏；③可扩展——任意新增插件/审计/统计订阅 tool.executed 即可联动，无需改核心执行链路。"),
            Triple("v1.181", "QQ 对话自然化（移除静默冷却 + 过程推送配额保护）", "让 QQ 像微信一样自然接话、长任务反馈不中断：①移除 3 秒静默吞消息——AI 路径原 onCooldown 3s 会把用户 3 秒内连发的不同消息静默吞掉（无任何回复），表现 QQ 不接话、像被指令了一下；改为仅同内容防刷屏——3 秒内相同内容才拦截，不同消息立即并发处理（v1.166 并发池），QQ 恢复有来有回连续对话；②过程推送配额保护——QQ 主动消息有每日配额，长任务多轮工具调用逐条烧会提前耗尽配额导致中途推送全失败；单次任务过程推送（💭/🔧/✅）默认最多 5 条（可配 qq_progress_budget），超预算后静默、把配额留给最终回复（必达），微信无此限制不受影响。"),
            Triple("v1.180", "QQ 在线静默守护（修复微信能聊QQ收不到消息）", "根治 QQ 机器人「状态在线却收不到消息」的假死问题：①根因——QQ 官方 WebSocket 在推送通道损坏时不会主动报错（状态仍 ONLINE），旧掉线监控只看 ERROR/OFFLINE 检测不到，表现为微信（长轮询主动拉）正常、QQ（WS 被动收）失灵；②在线假死检测——QqGatewayClient 记录最后一次收到业务消息（Dispatch）的时间 lastDispatchAtMs，READY/群消息/私聊消息都刷新；③静默守护——掉线监控增强：状态 ONLINE 但超过阈值分钟无任何业务消息推送 → 判定通道假死自动重启（默认 30 分钟，可配 qq_silent_guard_min，设 0 关闭）。"),
            Triple("v1.179", "三渠道（QQ/微信）全面接入事件总线", "补全 v1.178 统一消息管道的三渠道覆盖：①QQ 群消息进入管道时发布 message.received 事件（带 groupOpenid 群语义），QQ 私聊消息同样接入；②微信消息进入管道时发布 message.received 事件；③三渠道闭环：内置聊天 + QQ + 微信全部走统一事件总线，任何新增能力只需订阅事件即可三端同时生效。"),
            Triple("v1.178", "统一消息管道 + 事件总线 + 平台适配（三渠道接入）", "把学习到的架构思想真正落进网关主项目：①新增 MessageBus（消息总线）+ MessagePipeline（可插拔管道），把内置聊天/QQ/微信三渠道散落的消息处理收拢成统一入口；②责任链式 Stage（白名单→限流→Agent→回复），每段可插拔可独立开关，新增能力只需加一个 Stage；③平台适配器模式：三渠道差异收敛到适配层，核心逻辑只写一次，新增渠道只需实现一个适配器；④事件驱动解耦：消息收发/回复/工具调用/记忆存取全部走事件总线，各模块解耦，新增插件只需订阅事件。"),
            Triple("v1.177", "记忆智能化：个人信息自动提炼 + 主动回忆 + 智能体体验打磨", "①个人信息自动提炼：对话中用户主动透露的名字/职业/喜好/习惯/家庭/重要约定等信息，按规则识别为高价值长期记忆（importance 高），与普通寒暄分开沉淀，检索时优先命中。②主动回忆：新消息出现「上次/之前/我记得/名字/你叫什么」等回顾信号时，自动调 getMemoriesWithHints 翻阅命中记录注入上下文，机器人像老朋友一样自然接话、不遗忘重要约定。③记忆注入更聪明：按 importance + 最近访问排序，控制注入条数防刷屏；寒暄不背诵、重要不遗忘。④智能体体验打磨：工具过程推送一句话同步进度，结果不刷屏。"),
            Triple("v1.176", "内置聊天接入沙盒工具 + 存储治理铁律", "①修复内置聊天不调用工具的真正根因：AdminApi.chat 构造 messages 时漏注入 SandboxEngine.SYSTEM_PROMPT（QQ/微信均有、独缺内置聊天），模型看不到任何工具知识库（含 linux_run）从不输出调用标签，导致「执行一半就卡住/不会用 Linux」。已补注入，内置聊天现与 QQ/微信一致可自主调度全部沙盒工具。②Linux 端到端验证通过：内置聊天要求「用 Linux 执行 uname」→ 模型自主 [[沙盒:linux_run(cmd=uname -a)]] → qtai-sj 专属终端 proot 真实执行成功（x86_64 Linux）。③proot 固化进 Docker 镜像（服务器 Dockerfile 补 proot/tar/xz-utils + COPY 修正），容器重启不再丢。④存储治理铁律：每次部署必清旧包/镜像/缓存/日志/tmp 并复核磁盘，防存储 100% 爆满锁机（本次真实事故教训已写 DEV_GUIDE 部署章节）。"),
            Triple("v1.175", "Linux接入智能体 + 沙盒卡顿修复 + 执行可见", "①Linux 系统接入沙盒智能体：qtai-sj 新增 linux_run（在 Linux 系统执行命令）/ linux_list（列出 Linux 终端会话）/ linux_create（新建 Linux 终端）三个工具，QQ/微信/内置聊天三渠道均可用，智能体自己会调用 Linux 专属终端干活（如装软件/跑脚本/查系统）。②执行卡住修复：Linux 命令改异步任务机制（长任务后台跑、轮询查结果），不再同步阻塞 30 秒卡死沙盒；沙盒 withTimeout 35s 与机器人单轮 60s 对齐，消除 Agent 循环卡点。③执行可见：AgentRunTracker 循环结束/异常自动标记状态，实时沙盒面板能看清每步干到哪、为何停。"),
            Triple("v1.174", "隐藏延伸至测速/OpenAI接口 + 沙盒Agent运行可视化 + Linux终端系统", "①隐藏功能延伸：模型按用户隐藏不再只过滤模型管理页列表——首页测速排行、OpenAI 兼容接口 /v1/models 同样按当前用户隐藏模型过滤（跟停用一个道理，隐藏=对你彻底不可见不可用）。②沙盒 Agent 运行可视化：新增实时运行状态面板，QQ/微信/内置聊天 正在跑的 Agent 任务（轮次/工具调用/结果/状态）实时推送后台，按绑定用户隔离，群内消息保持简洁不再刷屏过程。③Linux 终端系统：终端页新增「Linux 系统」能力，可下载安装适配的 Ubuntu/Linux rootfs（proot 用户态运行），从此网关内有真实 Linux 环境；新建终端可改时长（默认30分钟/可永久），qtai-sj 专属永久终端不可删除、Agent 可操作。"),
            Triple("v1.173", "服务商Key密码验证提取 + 模型按用户隐藏", "①服务商 API Key 全面脱敏：后台服务商列表 Key 一律掩码显示（管理员也不例外），不再直接明文展示任何人的 Key。②密码验证提取：新增 POST /api/providers/{id}/reveal，需输入该服务商添加者（属主）的登录密码（BCrypt 校验）才能提取完整 Key；系统级服务商验证当前管理员自己的密码；其他管理员也无法直接查看，杜绝互相窥探。③模型按用户隐藏：模型列表每行新增「隐藏」按钮，隐藏后该模型对当前用户关闭显示（纯按用户隔离，非全局）；提供「显示已隐藏」开关随时恢复。④全员可用：后台管理员、用户代理、普通用户都可对自己的模型列表执行隐藏/恢复，互不影响。"),
            Triple("v1.172", "预测式自动切换（思考阶段预热，故障转移毫秒级）", "对齐原APP v3.18.24 预测式预热：①思考阶段介入——当请求发出（含 QQ/微信/qtai-sj 大脑），自动记录当前模型特征（modelId/providerId/请求模态/用户池），触发三级预测预热；②三级预测策略——强制故障池当前命中模型的下一个（池序=切换优先）→ 测速排行榜当前模型的下一个健康模型 → 兜底全局最优模型；③连接预建——对预测目标发轻量 HEAD 请求（5s 超时、后台异步、失败静默），提前完成 TCP+TLS+HTTP/2 握手，连接放入 OkHttp 共享连接池（复用 UpstreamClient 200 连接池）；④切换零感知——故障转移时目标连接已就绪，切换到下一模型毫秒级完成；⑤命中统计——/api/status 新增 prewarm 状态（已预热目标/累计预热次数/累计命中次数），预热命中自动登记。完全后台异步，不阻塞主请求，不影响现有故障转移/测速逻辑。"),
            Triple("v1.171", "模型配置customAlias直接作对外别名 + 显示名按钮颜色修复", "①模型配置里单独模型的自定义别名（customAlias）直接对外生效：/v1/models 对这些模型追加密名条目（id=别名、display_name=别名、alias_of=真实模型），外部 APP 拉列表即看到别名；请求侧 GatewayProxy 实时反查 findModelByAlias（命中 customAlias → 映射回真实模型转发，带归属校验），配置里改别名立即生效，无需额外配置。②修复模型页「🏷️ 显示名管理」按钮文字看不见：青色文字在靛蓝背景上对比度不足，改纯白。③Shizuku 保活宿主APP与綦桐AI网关（RUN_IN_BACKGROUND/START_FOREGROUND/deviceidle 白名单/standby active）。"),
            Triple("v1.170", "模型试用401修复 + 模型自定义显示名(对外别名) + OpenAI余额查询", "①修复模型页「试用」按钮 401：tryModel 的 fetch 请求没带 Authorization 头（/api/chat/stream 强制 requireAuth），补 Bearer token 即可。②模型自定义显示名（对外别名）：复用 model_mappings 表并新增 owner_id 字段做用户隔离——管理员映射全局共享，普通用户可自建自己的别名（如「DeepSeek 免费」→ 真实 deepseek-chat）；/v1/models 对外列表在真实模型后追加别名条目（id=别名、display_name=自定义名），外部 APP 拉模型列表看到的就是自定义名，用别名请求时网关自动反查映射到真实模型转发（同一轮注册的全局/用户映射都能命中）；后台模型页新增「显示名」管理入口（管理员=全部映射，用户=自己的）。③OpenAI 兼容余额查询：新增 GET /v1/dashboard/billing/credit_grants（按 API Key 属主隔离，普通用户只看自己的余额/累计充值/配额用量；本地请求免 key 时归属 0 不泄露），对接方可像 OpenAI 一样查余额。④模型测速与速度排行沿用现有用户隔离逻辑不变（/api/status healthCache 只显示当前用户可见模型）。"),
            Triple("v1.169", "修复工具重复执行（Agent 循环跨轮去重 + 统一标签清洗）", "①根因：模型同一轮输出「[[沙盒:fn()]] 标签 + 正在调用 fn() 自然语言描述」或下一轮复述上一轮调用描述时，格式9（自然语言识别）无条件下启用 → parseCalls 把描述二次解析为真调用 → 同一工具被执行两遍（如「开一个终端开了俩」）。修复双保险：②解析侧跨轮去重：SandboxEngine 新增带 executed 集合的 parseCalls 重载 + callSignature（函数名+参数排序拼接），QQ/微信/AdminApi 三渠道 Agent 循环统一在循环外建 executedSigs，每次工具执行成功后登记签名，下一轮 parseCalls 自动过滤已执行过的调用——同一 fn+参数不会被二次执行，失败异常不登记、允许模型改参数重试；③回传侧统一清洗：新增 SandboxEngine.cleanCallTags 统一清洗器（覆盖原 QQ/微信各自 cleanFunctionTags 全部规则 + 新增「正在调用 fn()/调用 fn()/我需要调用 fn()」自然语言调用描述抹除），三渠道 cleanFunctionTags 全部改为委托它——从源头不给模型照抄的机会。④格式9 收紧：自然语言描述识别仅在严格格式一个都没命中时才启用，且函数名必须真实存在于知识库 KNOWN_FNS。"),
            Triple("v1.168", "QQ 私聊/群记忆场景隔离 + 会话防串台 + 聊天风格自然化", "①修复QQ私聊与群聊长期记忆串台：私聊和群聊现在各自独立读写记忆，不管是否管理员都不再串。绑定账号用户私聊用 qq_c2c、群聊用 qq_group:{群号}；未绑定用户私聊用 qq:c2c:{用户}、群聊用 qq:{群}:{成员}。读取时新场景记忆为空自动回退老数据，存量记忆不丢失。②会话历史 key 加 botId 前缀（{bot.id}:g:群:成员 / {bot.id}:c:用户），多机器人同手机不串台。③修复幽灵回调：被遗弃的旧 WebSocket 延迟回调不再触发误重连。④QQ 渠道新增聊天风格段：说话更像真人朋友，但沙盒铁律不受影响（仅 QQ 渠道，微信侧不变）。"),
            Triple("v1.167", "修复机器人上下文串台（问他这个他说那个）", "根因：Agent 循环把工具调用文本+工具执行结果写入多轮历史，且用户原文滞后补写、收尾重复/缺失 assistant 写回、并发无同步保护 → 下一条新消息进来模型看到错乱上下文尾部，误判旧任务延续。修复（QQ/微信两侧同一套规则）：①入口幂等写入（清尾部脏user→锁内快照→写本次user，上限20）②删工具过程写历史（只在本请求临时上下文传递）③删循环内补写user④收敛/普通/非沙盒三条收尾路径统一只写assistant 最终回复+归属保护（尾部已不是自己user原文则放弃）⑤全部 hist 读写 synchronized 防并发异常。QQ群聊/私聊独立上下文、微信多bot按 bot.id:from 隔离保持不变。"),
            Triple("v1.166", "修复具体模型请求被强制池错误接管（连接卡顿/断连）", "v1.159 把强制故障池错误应用到所有请求，导致具体模型请求（如 deepseek-chat）被强制池接管、请求模型没置首、全部走池内模型还都失败→卡顿/断连。现对齐原APP精确语义：qtai-sj→强制切换（大脑绑定→用户池→全局池→活跃→智能路由兜底，按池顺序故障转移）；其他模型→测速排行（请求模型置首+强制池其余按序作候选，无池时按测速排行故障切换，不再接管请求）。保留v1.159主页系统动态持久化+强制池表格化展示。"),
            Triple("v1.159", "强制故障池对齐原APP结构 + 主页动态持久化", "①qtai-sj专用配置（大脑绑定）真正生效：请求qtai-sj时优先走大脑绑定→用户强制池→全局池→活跃模型，最后才是智能路由/测速排行兜底，不再一上来就跳测速排行。②强制池卡片改表格化展示（对齐测速排行榜：序号/模型/服务商/状态/操作列），每个模型独立一行，▲▼调序/点灯强制切换/移出池按钮分开独立。③新增gateway_logs表持久化系统动态（模型切换/测速完成/故障转移/启动停止），首页「⚡系统动态」先渲染最近10条历史、刷新不丢，再实时增量推送。修复WebUi顶栏VER历史残留。"),
            Triple("v1.158", "强制故障池支持调顺序（序号=切换优先）", "首页强制故障池每个模型新增▲▼排序按钮，点▲上移提高切换优先、点▼下移降低；序号=切换优先，越靠前越先尝试，故障转移严格按池顺序。接口 POST /api/gateway/forced-pool 新增 action=move（dir=up/down），管理员全局池、普通用户自己的池。沙盒 gateway_forced_pool 新增 move 动作+dir 参数，QQ/微信/qtai-sj 可远程调顺序。修复 WebUi 顶栏版本号 VER 历史残留（v1.133→v1.158）。"),
            Triple("v1.157", "六大能力升级（2FA安全 + 四件套 + 冒烟测试）", "两步验证2FA（TOTP，个人中心开启，登录需动态码，防暴力破解）。模型映射（外部请求名→内部模型列表按序路由故障转移）。表达式计费（按模型/角色/时段差异化定价，覆盖价或倍率）。渠道分组（fast/cheap/stable，用户请求组名只在该组内自动选模型）。记忆分组管理（按来源筛选+批量删除）。自动化冒烟测试（scripts/smoke_test.sh发版后自动验证核心链路）。"),
            Triple("v1.156", "机器人提速 + 元宝Bot下线 + 模型权重 + 在线试用", "QQ/微信回复提速（单轮超时90→60s、网关流式空闲300→120s全链路收敛，超时快速失败触发故障转移）。元宝Bot彻底下线（路由/菜单/表/前端全链路移除）。沙盒System Prompt新增自主式自动化编排铁律（失败自动重试2次/多步任务不中断/异步长任务轮询/批量并行/主动补全）。模型权重负载均衡（按渠道优先级加权落地：weight字段默认50，故障转移同延迟权重高优先）。Playground在线试用（模型页每行「试用」按钮，弹窗输入流式试玩）。"),
            Triple("v1.155", "智能体全接口对齐：网关接口全部开放给沙盒 Agent", "沙盒智能体（QQ/微信/qtai-sj）新增 40+ 网关函数，实现后台全部接口远程可控：价格表查询/自定义维护、用量统计、网关总览、系统监控、数据备份/恢复、套餐管理、卡密生成/兑换、SSH 远程执行、工单列表/创建/详情、操作/登录/QQ/微信日志、记忆库查看/添加/清空、QQ用户列表/积分调整、网关全局启停、我的API开关、活跃模型查看/切换、强制故障池管理、自动测速开关、通知配置查看/测试发送、路由规则增删查、我的会话列表。按用户/管理员双层权限隔离，普通用户只读+自助，管理员全权。"),
            Triple("v1.154", "用户管理菜单修复 + 价格表可维护 + 个人中心额度显示", "修复用户管理菜单消失（历史版本误删入口，视图/loader一直在，已补回）。模型价格表可手动维护：新增 model_prices 表+接口（GET/POST/DELETE/clear），管理员可在价格表页添加/编辑/删除/清空自定义价格，计费优先级：自定义表→模型单价→内置表。个人中心账户卡补额度使用+到期时间显示。扫bug：价格表只读→可维护全链路，计费取价逻辑对齐自定义表（余额检查+扣费两处）"),
            Triple("v1.153", "心跳指定目标推送 + 记忆并入总记忆多选 + 页面多选下拉", "心跳推送只发指定目标：不再全群/全联系人广播（QQ发配置的群 heartbeat_target_qq，微信发配置的openid heartbeat_target_wx，没配兜底发第一个群/最近联系人）。记忆并入总记忆+备注来源：管理员记忆页可见全部来源（账号/QQ用户/微信用户/QQ群），每条备注来源；普通用户只看自己的。记忆页多选：复选框全选+批量删除+按来源筛选下拉。模型页多选改下拉：批量操作从按钮改下拉（批量启用/停用/设公用/删除）+执行。服务商页多选：全选+下拉批量删除/启用/停用。修复记忆批量删除接口类型错误、心跳推送目标逻辑"),
            Triple("v1.152", "修复长文截断 + Agent 半途而废（干完才停）", "修复长文被截断：工具结果推送从 take(120) 摘要改为完整推送（QQ/微信单工具+并行全改）。修复「说要继续查却停了」：Agent 循环里模型说继续查/接着弄/下一步但没输出调用标签时原来直接 break，现在识别继续意图并引导输出真标签再执行（最多2次仍无调用才收尾），像自主 Agent 一样干不完绝不听。closeBody 收敛放开：最终答复强调该长则长、分多段列表输出，不再压缩成一句话。分段推送确认无丢尾巴"),
            Triple("v1.151", "全部模型走沙盒Agent + 重要消息主动推送 + 自主化", "QQ/微信全部模型走沙盒 Agent：以前只有配 qtai-sj 的机器人有工具调度能力，现在无论配哪个模型都进完整沙盒 Agent 循环（自主规划→调工具→结果回填→多轮执行轮数20）。心跳引擎新增模型健康告警（可用模型占比<30%自动汇报，QQ群+微信双推）。沙盒新增铁律7重要消息醒目呈现（关键结果前置/异常主动汇报/过程克制结果满足）。web_browse 权限表补齐。沙盒自主化：自主循环/并行批处理/异步终端轮询/主动记忆检索/技能自提炼/网页浏览/模型健康感知"),
            Triple("v1.150", "十项体验升级：官网首页/权限收紧/模态路由/多选/智能体增强", "官网首页上线（/ 根路径未登录显示官网，已登录进控制台）；网关开关仅管理员可操作（普通用户隐藏+403，独立 user-toggle 管自己的 API 开关）；服务商 Key 仅原添加者可见（非属主 **** + 提示）；网关设置新增模态路由（文本/图片/语音/视频/输入/输出 六类可指定固定模型，不设置默认全通）；QQ 机器人掉线重连退避改进（连续失败10次固定60s周期，连上复位，掉线自动恢复不用重启容器）；系统动态去重+只留重要事件+样式低调；模型页多选批量操作（全选/批量启停/设公用/删除）；智能体新增 web_browse 网页浏览（抓取标题/正文/链接，felinks 式）；反代理文档更新官网首页说明"),
            Triple("v1.149", "修复服务商同步模型全部失败（SQLite 参数错位）", "修复「服务商获取模型仍失败」真正根因：addModel 的 INSERT 语句 16 个占位符却传了 19 个参数（v1.105 加授权字段时尾部 supportsVision/Audio/Video 重复复制三遍）→ JDBC「Parameter index out of range」异常，只要该服务商有新增模型同步就必然失败。排查过程：容器内实测上游 /v1/models 全部 HTTP 200、key 有效、itboy 62 个模型都能拉到，但落库为 0 → 定位 SQL 参数不匹配。已修复参数对齐；顺带全库扫描其他 INSERT 均正常"),
            Triple("v1.148", "服务商获取模型失败精准修复", "修复「服务商无法获取模型」：同步模型固定走代理通道导致直连服务商全失败。改为直连+代理双通道（优先直连，失败切代理兜底）；区分具体错误原因展示给前端（网络不通/401鉴权失败/403/404接口不支持/429限流/5xx/格式异常）；兼容 Ollama models[] 与 OpenAI data[] 两种返回格式"),
            Triple("v1.133", "机器人全面审计修复（自主闭环式）", "审计 QQ/微信 askModel 代码定位并修复 7 大缺陷：①微信 loop++ 双递增 bug（每轮+2 → 任务最多跑10轮就被截断=「卡住」元凶）②QQ 缺假调用引导（模型说在调用但没输出标签 → 直接中断，对齐微信 v77）③QQ 单工具执行无异常保护（execute 抛异常 → 整个任务崩溃）④QQ 预推假思考（一进循环就推「正在处理」，与实际脱节，改真思考）⑤hist 不记执行结果（「接着弄」时模型看不到之前干了啥，上下文断档）⑥微信 send lambda 无异常保护（推送失败中断 AI 思考）⑦循环内记录工具调用结果到上下文（连续操作上下文不断链）"),
            Triple("v1.131", "机器人不重复内容（自主式收敛修复）", "修复「重复执行里的内容」：过程推送已实时展示工具结果但最终回复模型又复述。QQ 补 closeBody 最终收敛（循环结束且执行过工具→单独调模型生成简短自然收尾，绝不复述）；newPrompt 精修明确用户已看到结果只做决策严禁重复粘贴；自主闭环式精髓（过程实时推送+最终简洁收尾）"),
            Triple("v1.130", "机器人自主智能进化（QQ/微信）", "QQ/微信 Agent 循环从静默模式改为每步实时推送（💭调用工具→🔧执行细节→✅每步结果→继续下一步）；真思考模式（不再预先推假的思考中，模型真调用才推进展，无调用直接出答案）；进度心跳 30s→10s（长任务不显卡死）；连续操作轮数20不停息，用户不喊停止一直干一直推；停止指令即时打断保留"),
            Triple("v1.128b", "修复内置聊天 401 流式失败", "内置聊天发消息报「流式请求失败（401）」：v1.127 前端直调网关 /v1/chat/completions 用了后台登录 token，而网关只认 sk- API Key。新增 /api/chat/stream 后端 SSE 流式代理（后台登录鉴权→回环转发网关→SSE 字节透传），前端改走新接口，保留打字机流式+思考实时展示"),
            Triple("v1.128", "悬浮胶囊玻璃顶栏", "顶栏悬浮胶囊化（顶部10px留白+左右16px边距+圆角+阴影）；侧边栏/内容区/聊天/toast 全端联动适配；保留聊天顶部不被遮挡、底部输入框贴导航"),
            Triple("v1.127", "内置聊天 SSE 流式流水", "内置聊天改为流式输出（fetch ReadableStream 逐字渲染，打字机效果）；流式中实时展示思考过程折叠（reasoning_content分块累积）；流式完成后自动落库（新会话自动生成ID），历史消息仍走结构化渲染；60ms防抖渲染长回复不卡顿"),
            Triple("v1.123", "性能监控实时化 + 多模态自动切换（图片/语音/视频）", "首页性能监控每10秒自动刷新（内存/线程/GC/流量/缓存命中率）；模型编辑页新增图片理解🖼/语音🎤/视频🎬三能力勾选+列表标识；发送图片/语音/视频请求自动识别模态（支持OpenAI多模态格式），故障转移优先选支持该模态的模型；旧库自动补三列"),
            Triple("v1.122", "聊天 Markdown 渲染全面增强 + 消息一键复制", "标题/表格/无序有序列表/任务清单(- [x])/引用块/行内代码/斜体/链接全部原生渲染；每条助手回复右上角加📋一键复制按钮（含代码/表格原文）；表格引用任务配套样式（主色边框、hover高亮、响应式滚动）"),
            Triple("v1.121", "聊天理解链结构化流水渲染（思考→工具→结果→答案）", "助手回复里的思考过程/工具调用/工具结果/最终答案自动拆成折叠卡片按顺序铺开（💭思考卡/🔧工具调用卡/📦结果卡，点击展开收起）；多轮工具自动成组「思考与工具(N)」；打开旧会话自动对历史消息结构化；纯自研内容解析器（thinking/think/tool/tool_result/search/details），无外部依赖"),
            Triple("v1.120", "聊天界面全新改版（全屏贴合）", "左上角☰三横线展开/关闭会话列表抽屉；聊天区撑满整个可视区不再中间留白；消息气泡圆角优化+用户气泡主色半透明+输入框胶囊样式；移动端会话抽屉84vw紧凑撑满避开底部导航"),
            Triple("v1.118", "技能/工具用户自管理", "QQ/微信发「添加技能 名称|触发词|回复内容」创建自己的技能，「我的技能/删除技能 编号/停用技能 编号」管理；qtai-sj 新增 skill_my/add/del/toggle（普通用户可加自己的技能，管理员可管公共）；三端自动生效；技能归属隔离"),
            Triple("v1.117", "机器人全接口远程化", "网关全部功能远程可查可改：新增 provider_list/add/update/delete/enable/disable、model_set_name/price/public/authorized/delete、api_key_list/create/delete、user_list/set_balance/set_role/delete、config_get/set、announcement_list/add/delete、ticket_reply/close 等智能体管理函数；QQ/微信/qtai-sj 三通道共用；权限模型：管理员全量读写，普通用户只读自己的，公告人人可读"),
            Triple("v1.116", "页面重划+机器人流畅性三连修+Git版本查询", "个人中心/网关设置重划（人格/改密/大脑绑定/语言/限流移个人中心）；机器人停止即时生效（发停止立即中断模型调用）；不间断追问（执行中发新消息立即接入上下文继续干）；Agent轮数8→20单轮等待90秒（多思考不停息）；长任务每30秒推进度；qtai-sj新增git_version/git_log查版本与提交历史"),
            Triple("v1.115", "记忆补全+扣费显示+统计并发安全", "微信长期记忆补全（未绑定用户按openid记忆，对齐QQ）；新增群级公共记忆（群内话题公共沉淀、成员共享上下文）；余额账单小额扣费4位小数显示（不再显示¥0.00）；API Key标签改参数传递（修复万人并发下按密钥统计串号/不同步）；普通用户用量统计补上行/下行字节列；新增微信/群记忆管理接口"),
            Triple("v1.114", "功能快捷面板（QQ/微信）", "QQ/微信发「功能/帮助/怎么用」一键看常用指令（签到/查余额/网关状态/体检/提醒/待办/切换人格/画图等），管理员额外显示管理指令"),
            Triple("v1.113", "人格切换（多角色对话）", "QQ/微信发「切换人格 程序员/知心姐姐/翻译官/老师/助手/默认」切换qtai-sj角色卡，对话风格随之改变，按用户独立存储；发「查看人格」看当前设定"),
            Triple("v1.112", "qtai-sj 更聪明（主动记忆+任务节奏+对话温度）", "主动用记忆回忆上下文；复杂任务先给一句话计划再执行、关键步骤简短同步不刷屏；对话口语化有温度自然回应；追问有度一次只问最关键的1个问题"),
            Triple("v1.111", "菜单分类重构+网关设置瘦身", "菜单重分类为5大板块（概览/模型接入/机器人/智能体/系统）；网关设置改管理员专属，个人配置归位个人中心；用户隔离全面核验（技能/工作流/MCP/工单/日志/公告按当前用户隔离）"),
            Triple("v1.110", "静默Agent+充值权限修复+机器人掉线修复", "修复严重bug：充值/扣款技能无管理员校验（任何用户可给自己充钱）→已加管理员/代理守卫；Agent静默模式（QQ/微信）思考→找工具→只回最终结果；qtai-sj智能理解增强；机器人掉线自动重连优化"),
            Triple("v1.109", "费用修复 + API 持久不掉线（超时兜底）", "费用不再0.000——模型未设自定义价时自动用价格表默认价计费；非流式请求加60s读超时+120s总超时，流式SSE加5分钟空闲超时，上游挂起快速失败→故障转移→友好提示，对接者不再收重试5遍不回复"),
            Triple("v1.108", "用量统计修复（token/费用/密钥统计全正常）", "修复API密钥用量统计不到（currentApiKeyLabel从未赋值→从请求attributes读取）；修复流式token全0（SSE流内解析usage）；按模型用量汇总加删除按钮；传输明细费用随token正确计算"),
            Triple("v1.107", "用量统计完善 + 万人并发 + 多项体验修复", "按API密钥用量可单独删除某Key统计；OkHttp连接池5→200每host并发200 Dispatcher256线程顶万人并发；/v1/models按测速排序附healthy修复不可用模型返回空白；余额扣费流水备注带模型名；管理员可调整用户余额和累计充值；移除智能工具页；弹窗支持滚动；首页统计卡片与网关控制隔开"),
            Triple("v1.106", "对外模型展示服务商 P 标识", "对外 /v1/models 每个模型显示「P几·模型名」（服务商自定义ID或P+ID），新增 provider_label/provider_name 字段；后台模型页/聊天下拉/密钥选择器同步显示 P 标识，前后台一一对应"),
            Triple("v1.105", "密钥页模型用户隔离 + 模型可授权用户", "密钥添加/编辑可选模型动态按当前用户隔离（管理员=全部，普通用户=公用+自己的+被授权）；模型可授权给指定用户/代理单独使用（授权用户+属主可见，配合自定义单价独立收费）；网关API与/v1/models按API Key属主隔离模型列表"),
            Triple("v1.104", "admin 页面 JS 语法错误修复", "修复 admin 页 SyntaxError（missing ) after argument list）：文件管理器重命名/删除按钮传文件名由引号转义改为 encodeURIComponent 传参、函数内 decodeURIComponent 还原；修复 fmLoad/fmGlob/fmRename/fmDelete 函数闭合结构错乱"),
            Triple("v1.103", "SSH持久化 + 文件管理增强 + Agent进度 + 每日体检", "SSH配置存数据库重启不丢；文件管理器新增重命名/删除（安全护栏）；QQ/微信多步执行显示第N步/共M步进度；启动预置每天8点 sys_health 体检任务（幂等）"),
            Triple("v1.102", "计划任务到期执行真动作", "定时任务 content 支持前缀分派——cmd:命令跑终端 / wf:工作流名触发工作流 / mail:收件人|主题|内容发邮件 / 默认纯提醒；到点自动执行并随心跳推送结果"),
            Triple("v1.101", "Agent 卡顿修复（说执行必返回）", "模型调用加总超时兜底（QQ 45s/微信 40s）——上游模型慢或挂起时快速返回处理超时提示，不再让用户干等，Agent 循环不会无限卡住"),
            Triple("v1.100", "UI修复 + 终端增强 + 指南同步", "修复移动端侧边栏「关于我们」被底部导航遮挡、终端「永久」时长被误存30分钟；关于页更新日志与 README 同步全量展示；终端新增文件管理/共享存储挂载增强"),
            Triple("v1.99", "待办列表显示提醒时间", "todo_list 每条待办显示提醒时间（⏰ MM-dd HH:mm 提醒 / 已提醒），配合 v1.98 待办到点提醒闭环"),
            Triple("v1.98", "待办到点提醒闭环", "todo_add 支持 remind_minutes（多少分钟后提醒），到点自动推送 QQ 群 + 微信（todos 表加 remind_at/remind_sent 列 + 每 5 秒调度器扫到期，防重复推送）"),
            Triple("v1.97", "智能路由", "简单问题自动走便宜快模型（mini/flash/lite 按延迟排序），复杂任务自动选强模型（pro/max/sonnet/deepseek-r1 按上下文+延迟）；用户点灯/强制池仍最高优先"),
            Triple("v1.96", "内置聊天页自定义技能自动触发", "skills 表技能命中触发词直接执行（对齐 QQ/微信）——skill 编码走网关技能执行器、沙盒函数名走沙盒、固定回复直接发文本、其他走工作流引擎"),
            Triple("v1.95", "工作流模板市场 + 沙盒函数兼容", "后台工作流页新增模板市场（每日网关体检/余额报告/模型速查）一键创建；工作流/技能里的 skill 步骤支持沙盒函数名（sys_health/cache_stats/update_logs 等）"),
            Triple("v1.94", "技能市场 + 自定义技能真执行", "后台技能页新增技能市场（10个常用技能包一键安装）；修复自定义技能命中只发文本不执行的bug——按动作类型真执行（技能编码/沙盒函数/固定回复/工作流）"),
            Triple("v1.93", "响应缓存后台管理", "设置页新增启用响应缓存开关+缓存统计按钮（实时看条数/命中次数/一键清空），新增缓存统计与清理接口"),
            Triple("v1.92", "网关增强：响应缓存+记忆闭环+技能自进化", "相同请求5分钟缓存命中直接返回（实测快480倍）；微信qtai-sj模式也沉淀长期记忆；skill_auto_learn模型完成任务主动沉淀可复用技能；SYSTEM_PROMPT新增自进化引导"),
            Triple("v1.91", "QQ机器人稳定化", "修复掉线重连Timer叠加、换token失败杀旧连接、启停按钮不动态三大问题；掉线自动重登提速到60秒"),
            Triple("v1.90", "技能自动触发 + 图像生成封装", "skill_learn学会的技能按触发词自动匹配执行（QQ/微信全通道）；image_gen沙盒函数真出图（优先本地画图通道）"),
            Triple("v1.84", "周期任务调度引擎", "新增标准 cron 周期任务：支持 分 时 日 月 周 表达式（如 0 8 * * * 每天8点、*/30 * * * * 每30分钟），到期自动执行并滚动到下一周期"),
            Triple("v1.83", "返回内容不截断", "工具执行结果/工作流/终端大输出完整推送，超长自动分多条不丢内容"),
            Triple("v1.82", "并行工具执行", "Agent 多工具并发执行，批量查询几秒全出"),
            Triple("v1.81", "执行纪律强化", "说了就必须做/少问多干/交付真实成果/完成前自我验证/并行批处理"),
            Triple("v1.80", "邮件发送", "新增邮件发送真功能，根除假调用"),
            Triple("v1.79", "MCP 增强 + 沙盒隔离", "MCP 工具 schema 面板、连接状态、终端按用户隔离"),
            Triple("v1.78", "微信回复去重", "工具结果实时推送后最终回复不重复"),
            Triple("v1.77", "假调用修复", "自然语言描述也能识别执行"),
            Triple("v1.76", "心跳高级配置 + 计划任务 + 远程启停 + 微信提醒/记忆", "网关设置页心跳UI、计划任务表、机器人远程启停、微信提醒/记忆"),
            Triple("v1.75", "qtai-sj 真人化", "自主找工具、思考推送、自由停止"),
            Triple("v1.74", "微信多轮上下文", "微信 Agent 循环 + 思考推送 + 每用户隔离"),
            Triple("v1.73", "微信功能对齐QQ", "技能/游戏/插件/工作流微信全打通"),
            Triple("v1.72", "智能工具真融合", "状态一览 + 微信动态预览 + 日志管理"),
            Triple("v1.71", "大消息分段 + 人设生效", "超长消息分多条推送，人设始终注入"),
            Triple("v1.70", "微信编辑修复", "编辑保存不覆盖 token")
        )
        // ★ v1.168 修复更新日志排序：addUpdateLog 默认用当前时间戳，每次启动遍历会把历史版本 released_at 刷新成无序值
        //   （旧版本反而排最前）。改为按列表索引（新→旧）显式递减时间戳，ORDER BY released_at DESC 恒为最新在前。
        val now = System.currentTimeMillis()
        logs.forEachIndexed { idx, (v, t, d) -> addUpdateLog(v, t, d, now - idx * 60000L) }
    }

    fun markScheduledTaskDone(id: Long) {
        stmt("UPDATE scheduled_tasks SET status='done' WHERE id=?", id)
    }

    /** ★ v84/v85 周期/循环任务推进：执行后把 run_at 推到下一时刻（cron→下一匹配；interval→+间隔分钟；否则 done） */
    fun advanceScheduledTask(id: Long, cronExpr: String, intervalMinutes: Int, now: Long) {
        if (cronExpr.isNotBlank()) {
            val next = com.qitong.gateway.sandbox.CronExpression.parse(cronExpr)?.next(now)
            if (next != null) {
                stmt("UPDATE scheduled_tasks SET run_at=?, status='pending' WHERE id=?", next, id)
            } else {
                stmt("UPDATE scheduled_tasks SET status='done' WHERE id=?", id)
            }
        } else if (intervalMinutes > 0) {
            // 固定间隔循环：下次 = now + interval
            stmt("UPDATE scheduled_tasks SET run_at=?, status='pending' WHERE id=?", now + intervalMinutes * 60_000L, id)
        } else {
            stmt("UPDATE scheduled_tasks SET status='done' WHERE id=?", id)
        }
    }

    fun cancelScheduledTask(id: Long, userOpenid: String? = null) {
        if (userOpenid != null) stmt("UPDATE scheduled_tasks SET status='cancelled' WHERE id=? AND user_openid=?", id, userOpenid)
        else stmt("UPDATE scheduled_tasks SET status='cancelled' WHERE id=?", id)
    }

    // ============ 待办任务（v88：QQ/微信/qtai-sj 通用；v98 加到点提醒） ============

    fun addTodo(userOpenid: String, channel: String, content: String, remindAt: Long = 0): Long {
        stmt(
            "INSERT INTO todos (user_openid,channel,content,done,created_at,remind_at) VALUES (?,?,?,0,?,?)",
            userOpenid, channel, content, System.currentTimeMillis(), remindAt
        )
        return lastInsertId()
    }

    /** ★ v98 到期待办提醒：remind_at<=now 且未推送 且未完成 */
    fun getDueTodoReminders(now: Long): List<Map<String, Any?>> =
        query("SELECT * FROM todos WHERE done=0 AND remind_at>0 AND remind_sent=0 AND remind_at<=?", now).map {
            mapOf(
                "id" to ((it["id"] as Number).toLong()),
                "userOpenid" to (it["user_openid"] as? String ?: ""),
                "channel" to (it["channel"] as? String ?: "qq"),
                "content" to (it["content"] as? String ?: "")
            )
        }

    /** ★ v98 标记待办提醒已推送 */
    fun markTodoReminded(id: Long) {
        stmt("UPDATE todos SET remind_sent=1 WHERE id=?", id)
    }

    fun getTodos(userOpenid: String, includeDone: Boolean = false): List<Map<String, Any?>> {
        val cond = if (includeDone) "user_openid=?" else "user_openid=? AND done=0"
        return query("SELECT * FROM todos WHERE $cond ORDER BY done ASC, id DESC LIMIT 100", userOpenid).map {
            mapOf(
                "id" to ((it["id"] as Number).toLong()),
                "content" to (it["content"] as? String ?: ""),
                "done" to ((it["done"] as? Number)?.toInt() ?: 0),
                "createdAt" to ((it["created_at"] as? Number)?.toLong() ?: 0),
                "doneAt" to ((it["done_at"] as? Number)?.toLong() ?: 0),
                "remindAt" to ((it["remind_at"] as? Number)?.toLong() ?: 0),
                "remindSent" to ((it["remind_sent"] as? Number)?.toInt() ?: 0)
            )
        }
    }

    fun markTodoDone(id: Long, userOpenid: String): Boolean {
        stmt("UPDATE todos SET done=1, done_at=? WHERE id=? AND user_openid=?", System.currentTimeMillis(), id, userOpenid)
        return true
    }

    fun deleteTodo(id: Long, userOpenid: String) {
        stmt("DELETE FROM todos WHERE id=? AND user_openid=?", id, userOpenid)
    }

    // ============ SSH 配置持久化（v1.104：重启不丢） ============

    fun saveSshConfig(name: String, host: String, port: Int, username: String, password: String, privateKey: String = ""): Boolean {
        if (name.isBlank() || host.isBlank() || username.isBlank()) return false
        stmt(
            """INSERT INTO ssh_configs (name,host,port,username,password,private_key,created_at) VALUES (?,?,?,?,?,?,?)
               ON CONFLICT(name) DO UPDATE SET host=excluded.host, port=excluded.port, username=excluded.username,
               password=excluded.password, private_key=excluded.private_key""",
            name, host, port, username, password, privateKey, System.currentTimeMillis()
        )
        return true
    }

    fun listSshConfigs(): List<Map<String, Any?>> =
        query("SELECT * FROM ssh_configs ORDER BY created_at DESC").map {
            mapOf(
                "name" to (it["name"] as? String ?: ""),
                "host" to (it["host"] as? String ?: ""),
                "port" to ((it["port"] as? Number)?.toInt() ?: 22),
                "username" to (it["username"] as? String ?: ""),
                "hasPassword" to ((it["password"] as? String ?: "").isNotBlank())
            )
        }

    fun getSshConfig(name: String): Map<String, Any?>? =
        query("SELECT * FROM ssh_configs WHERE name=?", name).firstOrNull()?.let {
            mapOf(
                "name" to (it["name"] as? String ?: ""),
                "host" to (it["host"] as? String ?: ""),
                "port" to ((it["port"] as? Number)?.toInt() ?: 22),
                "username" to (it["username"] as? String ?: ""),
                "password" to (it["password"] as? String ?: ""),
                "privateKey" to (it["private_key"] as? String ?: "")
            )
        }

    fun deleteSshConfig(name: String): Boolean {
        stmt("DELETE FROM ssh_configs WHERE name=?", name)
        return true
    }

    // ============ 会话搜索（v88：跨对话检索历史记忆，对齐 session_search） ============

    /** ★ v88 简单记忆检索：按关键词在 brain_memory 里搜（LIKE 匹配 title/content），返回最近命中 */
    fun searchMemories(userId: Long, keyword: String, limit: Int = 8): List<Map<String, Any?>> {
        val kw = keyword.trim()
        if (kw.isBlank()) return emptyList()
        return query(
            "SELECT * FROM brain_memory WHERE user_id=? AND (title LIKE ? OR content LIKE ?) ORDER BY timestamp DESC LIMIT $limit",
            userId, "%$kw%", "%$kw%"
        ).map {
            mapOf(
                "id" to ((it["id"] as Number).toLong()),
                "title" to (it["title"] as? String ?: ""),
                "content" to (it["content"] as? String ?: ""),
                "timestamp" to ((it["timestamp"] as? Number)?.toLong() ?: 0)
            )
        }
    }

    // ============ 配置（替代 SharedPreferences） ============

    fun getAllConfigs(): List<Map<String, String>> =
        query("SELECT key, value FROM gateway_config").map { row ->
            mapOf(
                "key" to (row["key"] as? String ?: ""),
                "value" to (row["value"] as? String ?: "")
            )
        }

    fun getConfig(key: String, default: String = ""): String {
        return query("SELECT value FROM gateway_config WHERE key=?", key).firstOrNull()?.values?.firstOrNull()?.toString() ?: default
    }

    /**
     * ★ v1.318.7 按 LIKE 模式列出配置键（如 "model_fail_streak_%"）。
     * 用途：启动自愈时批量复位被历史脏数据污染的失败计数键。
     * 只返回 key，不返回 value，避免误用；空模式直接返回空列表。
     */
    fun listConfigKeysLike(likePattern: String): List<String> {
        if (likePattern.isBlank()) return emptyList()
        return runCatching {
            query("SELECT key FROM gateway_config WHERE key LIKE ?", likePattern)
                .mapNotNull { it.values.firstOrNull()?.toString()?.takeIf { k -> k.isNotBlank() } }
        }.getOrDefault(emptyList())
    }

    fun setConfig(key: String, value: String) {
        val exists = queryOne("SELECT COUNT(*) FROM gateway_config WHERE key=?", key) ?: 0
        if (exists > 0) {
            stmt("UPDATE gateway_config SET value=? WHERE key=?", value, key)
        } else {
            stmt("INSERT INTO gateway_config (key, value) VALUES (?,?)", key, value)
        }
    }

    /** 用户级配置：key = "user:{userId}:{confKey}" */
    fun getUserConfig(userId: Long, key: String, default: String = ""): String =
        getConfig("user:$userId:$key", default)

    fun setUserConfig(userId: Long, key: String, value: String) {
        setConfig("user:$userId:$key", value)
    }

    // ============ 登录会话（7天免登录） ============

    /** 保存会话token，days天后过期 */
    fun saveSession(token: String, userId: Long, days: Long) {
        val expires = System.currentTimeMillis() + days * 24 * 60 * 60 * 1000
        stmt("INSERT OR REPLACE INTO sessions (token, user_id, expires_at) VALUES (?,?,?)", token, userId, expires)
    }

    /** 按token取用户ID（过期返回null） */
    fun getSessionUser(token: String): Long? {
        val row = query("SELECT user_id, expires_at FROM sessions WHERE token=?", token).firstOrNull() ?: return null
        val expires = (row["expires_at"] as? Number)?.toLong() ?: 0
        if (System.currentTimeMillis() > expires) {
            stmt("DELETE FROM sessions WHERE token=?", token)
            return null
        }
        return (row["user_id"] as? Number)?.toLong()
    }

    /** 删除会话（注销） */
    fun deleteSession(token: String) {
        stmt("DELETE FROM sessions WHERE token=?", token)
    }

    fun getAllConfig(): Map<String, String> =
        query("SELECT * FROM gateway_config").associate { (it["key"] as? String ?: "") to (it["value"] as? String ?: "") }

    // ============ API 密钥 ============

    fun getApiKeys(): List<ApiKeyEntry> =
        query("SELECT * FROM api_keys ORDER BY created_at").map { rowToApiKey(it) }

    fun getApiKeysByOwner(ownerId: Long): List<ApiKeyEntry> =
        query("SELECT * FROM api_keys WHERE owner_id=0 OR owner_id=? ORDER BY created_at", ownerId).map { rowToApiKey(it) }

    private fun rowToApiKey(it: Map<String, Any?>): ApiKeyEntry = ApiKeyEntry(
        key = it["key"] as? String ?: "",
        label = it["label"] as? String ?: "",
        enabled = (it["enabled"] as? Number)?.toInt() == 1,
        allowedModels = (it["allowed_models"] as? String ?: "[]").let { s ->
            try { kotlinx.serialization.json.Json.decodeFromString<List<String>>(s) } catch (_: Exception) { emptyList() }
        },
        qtaiSjAccess = (it["qtai_sj_access"] as? Number)?.toInt() == 1,
        createdAt = (it["created_at"] as? Number)?.toLong() ?: 0,
        ownerId = (it["owner_id"] as? Number)?.toLong() ?: 0
    )

    fun addApiKey(e: ApiKeyEntry): Boolean {
        val exists = queryOne("SELECT COUNT(*) FROM api_keys WHERE key=?", e.key) ?: 0
        if (exists > 0) return false
        val allowed = kotlinx.serialization.json.Json.encodeToString(e.allowedModels)
        stmt("INSERT INTO api_keys (key,label,enabled,allowed_models,qtai_sj_access,created_at,owner_id) VALUES (?,?,?,?,?,?,?)", e.key, e.label, if (e.enabled) 1 else 0, allowed, if (e.qtaiSjAccess) 1 else 0, e.createdAt, e.ownerId)
        return true
    }

    fun deleteApiKey(key: String) {
        stmt("DELETE FROM api_keys WHERE key=?", key)
    }

    fun updateApiKey(e: ApiKeyEntry): Boolean {
        val exists = queryOne("SELECT COUNT(*) FROM api_keys WHERE key=?", e.key) ?: 0
        if (exists == 0L) return false
        val allowed = kotlinx.serialization.json.Json.encodeToString(e.allowedModels)
        stmt("UPDATE api_keys SET label=?,enabled=?,allowed_models=?,qtai_sj_access=?,owner_id=? WHERE key=?", e.label, if (e.enabled) 1 else 0, allowed, if (e.qtaiSjAccess) 1 else 0, e.ownerId, e.key)
        return true
    }

    fun validateApiKey(key: String): ApiKeyEntry? =
        query("SELECT * FROM api_keys WHERE key=? AND enabled=1", key).firstOrNull()?.let {
            ApiKeyEntry(
                key = it["key"] as? String ?: "",
                label = it["label"] as? String ?: "",
                enabled = true,
                allowedModels = (it["allowed_models"] as? String ?: "[]").let { s ->
                    try { kotlinx.serialization.json.Json.decodeFromString<List<String>>(s) } catch (_: Exception) { emptyList() }
                },
                qtaiSjAccess = (it["qtai_sj_access"] as? Number)?.toInt() == 1,
                createdAt = (it["created_at"] as? Number)?.toLong() ?: 0,
                ownerId = (it["owner_id"] as? Number)?.toLong() ?: 0
            )
        }

    // ============ 记忆配置（对齐原APP MemoryConfig：模型独立记忆） ============

    fun getMemoryConfig(userId: Long): Map<String, Any?> {
        val row = query("SELECT * FROM memory_config WHERE user_id=?", userId).firstOrNull()
        return mapOf(
            "userId" to userId,
            "enabled" to (((row?.get("enabled") as? Number)?.toInt() ?: 1) == 1),
            "saveMode" to (row?.get("save_mode") as? String ?: "normal"),
            "empathyLevel" to ((row?.get("empathy_level") as? Number)?.toInt() ?: 8),
            "thinkingDepth" to ((row?.get("thinking_depth") as? Number)?.toInt() ?: 3),
            "catchphrases" to (row?.get("catchphrases") as? String ?: ""),
            "forbiddenWords" to (row?.get("forbidden_words") as? String ?: ""),
            "expertise" to (row?.get("expertise") as? String ?: "全栈通用"),
            "communicationStyle" to (row?.get("communication_style") as? String ?: "自然亲切、像朋友聊天"),
            "modelIndependent" to (((row?.get("model_independent") as? Number)?.toInt() ?: 0) == 1)
        )
    }

    fun saveMemoryConfig(userId: Long, config: Map<String, Any?>) {
        val now = System.currentTimeMillis()
        val enabled = if ((config["enabled"] as? Boolean) == true) 1 else 0
        val saveMode = config["saveMode"] as? String ?: "normal"
        val empathy = (config["empathyLevel"] as? Number)?.toInt() ?: 8
        val thinking = (config["thinkingDepth"] as? Number)?.toInt() ?: 3
        val catchphrases = config["catchphrases"] as? String ?: ""
        val forbidden = config["forbiddenWords"] as? String ?: ""
        val expertise = config["expertise"] as? String ?: "全栈通用"
        val style = config["communicationStyle"] as? String ?: "自然亲切、像朋友聊天"
        val independent = if ((config["modelIndependent"] as? Boolean) == true) 1 else 0
        val exists = queryOne("SELECT COUNT(*) FROM memory_config WHERE user_id=?", userId) ?: 0
        if (exists > 0) {
            stmt("UPDATE memory_config SET enabled=?, save_mode=?, empathy_level=?, thinking_depth=?, catchphrases=?, forbidden_words=?, expertise=?, communication_style=?, model_independent=?, updated_at=? WHERE user_id=?",
                enabled, saveMode, empathy, thinking, catchphrases, forbidden, expertise, style, independent, now, userId)
        } else {
            stmt("INSERT INTO memory_config (user_id,enabled,save_mode,empathy_level,thinking_depth,catchphrases,forbidden_words,expertise,communication_style,model_independent,updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                userId, enabled, saveMode, empathy, thinking, catchphrases, forbidden, expertise, style, independent, now)
        }
    }

    // ============ 公告（管理员发布，首页顶部展示） ============

    fun getAnnouncements(limit: Int = 50): List<Map<String, Any?>> =
        query("SELECT * FROM announcements ORDER BY is_pinned DESC, created_at DESC LIMIT $limit").map {
            mapOf(
                "id" to ((it["id"] as Number).toLong()),
                "title" to (it["title"] as? String ?: ""),
                "content" to (it["content"] as? String ?: ""),
                "authorId" to ((it["author_id"] as? Number)?.toLong() ?: 0),
                "isPinned" to (((it["is_pinned"] as? Number)?.toInt() ?: 0) == 1),
                "createdAt" to ((it["created_at"] as? Number)?.toLong() ?: 0),
                "updatedAt" to ((it["updated_at"] as? Number)?.toLong() ?: 0)
            )
        }

    fun addAnnouncement(title: String, content: String, authorId: Long, isPinned: Boolean) {
        val now = System.currentTimeMillis()
        stmt("INSERT INTO announcements (title,content,author_id,is_pinned,created_at,updated_at) VALUES (?,?,?,?,?,?)",
            title, content, authorId, if (isPinned) 1 else 0, now, now)
    }

    fun updateAnnouncement(id: Long, title: String, content: String, isPinned: Boolean) {
        stmt("UPDATE announcements SET title=?, content=?, is_pinned=?, updated_at=? WHERE id=?",
            title, content, if (isPinned) 1 else 0, System.currentTimeMillis(), id)
    }

    fun deleteAnnouncement(id: Long) {
        stmt("DELETE FROM announcements WHERE id=?", id)
    }

    // ============ 工单（用户提交，管理员反馈，聊天式） ============

    fun getTickets(userId: Long?, isAdmin: Boolean, limit: Int = 100): List<Map<String, Any?>> {
        val sql = if (isAdmin) "SELECT * FROM tickets ORDER BY updated_at DESC LIMIT $limit"
            else "SELECT * FROM tickets WHERE user_id=? ORDER BY updated_at DESC LIMIT $limit"
        return (if (isAdmin) query(sql) else query(sql, userId)).map {
            mapOf(
                "id" to ((it["id"] as Number).toLong()),
                "userId" to ((it["user_id"] as? Number)?.toLong() ?: 0),
                "title" to (it["title"] as? String ?: ""),
                "status" to (it["status"] as? String ?: "open"),
                "createdAt" to ((it["created_at"] as? Number)?.toLong() ?: 0),
                "updatedAt" to ((it["updated_at"] as? Number)?.toLong() ?: 0),
                "closedAt" to ((it["closed_at"] as? Number)?.toLong() ?: 0),
                "lastMsg" to getTicketLastMessage((it["id"] as Number).toLong())
            )
        }
    }

    fun getTicketLastMessage(ticketId: Long): String =
        query("SELECT content FROM ticket_messages WHERE ticket_id=? ORDER BY id DESC LIMIT 1", ticketId)
            .firstOrNull()?.get("content") as? String ?: ""

    fun addTicket(userId: Long, title: String): Long {
        val now = System.currentTimeMillis()
        stmt("INSERT INTO tickets (user_id,title,status,created_at,updated_at) VALUES (?,?,?,?,?)",
            userId, title, "open", now, now)
        return lastInsertId()
    }

    fun getTicketMessages(ticketId: Long): List<Map<String, Any?>> =
        query("SELECT * FROM ticket_messages WHERE ticket_id=? ORDER BY id ASC", ticketId).map {
            mapOf(
                "id" to ((it["id"] as Number).toLong()),
                "ticketId" to ((it["ticket_id"] as? Number)?.toLong() ?: 0),
                "senderId" to ((it["sender_id"] as? Number)?.toLong() ?: 0),
                "role" to (it["role"] as? String ?: "user"),
                "content" to (it["content"] as? String ?: ""),
                "createdAt" to ((it["created_at"] as? Number)?.toLong() ?: 0)
            )
        }

    fun addTicketMessage(ticketId: Long, senderId: Long, role: String, content: String) {
        val now = System.currentTimeMillis()
        stmt("INSERT INTO ticket_messages (ticket_id,sender_id,role,content,created_at) VALUES (?,?,?,?,?)",
            ticketId, senderId, role, content, now)
        stmt("UPDATE tickets SET updated_at=? WHERE id=?", now, ticketId)
    }

    fun updateTicketStatus(ticketId: Long, status: String) {
        val closedAt = if (status == "closed") System.currentTimeMillis() else 0
        stmt("UPDATE tickets SET status=?, closed_at=?, updated_at=? WHERE id=?", status, closedAt, System.currentTimeMillis(), ticketId)
    }

    fun deleteTicket(ticketId: Long) {
        stmt("DELETE FROM tickets WHERE id=?", ticketId)
    }

    fun isTicketOwner(ticketId: Long, userId: Long): Boolean =
        (queryOne("SELECT user_id FROM tickets WHERE id=?", ticketId)?.takeIf { it == userId } ?: 0L) == userId

    // ============ 操作日志（管理员查看） ============

    fun addOpLog(userId: Long, username: String, action: String, detail: String, ip: String = "") {
        try {
            stmt("INSERT INTO op_logs (user_id,username,action,detail,ip,created_at) VALUES (?,?,?,?,?,?)",
                userId, username, action, detail, ip, System.currentTimeMillis())
        } catch (_: Exception) {}
    }

    // ============ Agent 运行状态持久化（P0-B：重启不丢） ============

    /** 写入/更新一条 Agent 运行记录（幂等 upsert） */
    fun upsertRun(id: String, channel: String, userKey: String, userName: String, status: String, round: Int,
                  currentAction: String, toolCall: String, toolResult: String, startedAt: Long, updatedAt: Long,
                  endReason: String = "") {
        try {
            stmt(
                """INSERT OR REPLACE INTO agent_runs (id,channel,user_key,user_name,status,round,current_action,tool_call,tool_result,started_at,updated_at,end_reason)
                   VALUES (?,?,?,?,?,?,?,?,?,?,?,?)""",
                id, channel, userKey, userName, status, round, currentAction, toolCall, toolResult, startedAt, updatedAt, endReason
            )
        } catch (_: Exception) {}
    }

    /** 按状态列出运行记录（按开始时间倒序） */
    fun listRunsByStatus(status: String, limit: Int = 100): List<Map<String, Any?>> = try {
        query(
            "SELECT * FROM agent_runs WHERE status=? ORDER BY started_at DESC LIMIT $limit", status
        ).map {
            mapOf(
                "id" to (it["id"] as? String ?: ""),
                "channel" to (it["channel"] as? String ?: ""),
                "userKey" to (it["user_key"] as? String ?: ""),
                "userName" to (it["user_name"] as? String ?: ""),
                "status" to (it["status"] as? String ?: ""),
                "round" to ((it["round"] as? Number)?.toInt() ?: 0),
                "currentAction" to (it["current_action"] as? String ?: ""),
                "toolCall" to (it["tool_call"] as? String ?: ""),
                "toolResult" to (it["tool_result"] as? String ?: ""),
                "startedAt" to ((it["started_at"] as? Number)?.toLong() ?: 0L),
                "updatedAt" to ((it["updated_at"] as? Number)?.toLong() ?: 0L)
            )
        }
    } catch (_: Exception) { emptyList() }

    /** 把库中所有 running 标记为 interrupted（启动时清理上次崩溃残留） */
    fun markRunsInterrupted() {
        try {
            stmt("UPDATE agent_runs SET status='interrupted', updated_at=? WHERE status='running'", System.currentTimeMillis())
        } catch (_: Exception) {}
    }

    /** 登录日志（宝塔风格：成功/失败 + IP + 详情） */
    fun addLoginLog(userId: Long, username: String, success: Boolean, ip: String, detail: String = "") {
        try {
            stmt("INSERT INTO login_logs (user_id,username,success,ip,detail,created_at) VALUES (?,?,?,?,?,?)",
                userId, username, if (success) 1 else 0, ip, detail, System.currentTimeMillis())
        } catch (_: Exception) {}
    }

    /** 登录日志查询：管理员=全部；普通用户=自己的 */
    fun getLoginLogs(userId: Long? = null, limit: Int = 200): List<Map<String, Any?>> {
        val list = if (userId != null && userId > 0) {
            query("SELECT * FROM login_logs WHERE user_id=? ORDER BY id DESC LIMIT $limit", userId)
        } else {
            query("SELECT * FROM login_logs ORDER BY id DESC LIMIT $limit")
        }
        return list.map {
            mapOf(
                "id" to ((it["id"] as Number).toLong()),
                "userId" to ((it["user_id"] as? Number)?.toLong() ?: 0),
                "username" to (it["username"] as? String ?: ""),
                "success" to ((it["success"] as? Number)?.toInt() == 1),
                "ip" to (it["ip"] as? String ?: ""),
                "detail" to (it["detail"] as? String ?: ""),
                "createdAt" to ((it["created_at"] as? Number)?.toLong() ?: 0)
            )
        }
    }

    /** 操作日志查询：管理员=全部；普通用户=自己的（用户独立） */
    fun getOpLogs(userId: Long? = null, limit: Int = 200): List<Map<String, Any?>> {
        val list = if (userId != null && userId > 0) {
            query("SELECT * FROM op_logs WHERE user_id=? ORDER BY id DESC LIMIT $limit", userId)
        } else {
            query("SELECT * FROM op_logs ORDER BY id DESC LIMIT $limit")
        }
        return list.map {
            mapOf(
                "id" to ((it["id"] as Number).toLong()),
                "userId" to ((it["user_id"] as? Number)?.toLong() ?: 0),
                "username" to (it["username"] as? String ?: ""),
                "action" to (it["action"] as? String ?: ""),
                "detail" to (it["detail"] as? String ?: ""),
                "ip" to (it["ip"] as? String ?: ""),
                "createdAt" to ((it["created_at"] as? Number)?.toLong() ?: 0)
            )
        }
    }

    fun clearOpLogs() {
        stmt("DELETE FROM op_logs")
    }

    fun clearLoginLogs() {
        stmt("DELETE FROM login_logs")
    }

    // ============ QQ 开放平台机器人 ============

    fun getQqBots(): List<Map<String, Any?>> =
        query("SELECT * FROM qq_bots ORDER BY id").map { row ->
            mapOf(
                "id" to ((row["id"] as Number).toLong()),
                "appid" to (row["appid"] as? String ?: ""),
                "token" to (row["token"] as? String ?: ""),
                "appSecret" to (row["app_secret"] as? String ?: ""),
                "useSandbox" to ((row["use_sandbox"] as? Number)?.toInt() == 1),
                "name" to (row["name"] as? String ?: ""),
                "botOpenid" to (row["bot_openid"] as? String ?: ""),
                "enabled" to ((row["enabled"] as? Number)?.toInt() == 1),
                "aiModel" to (row["ai_model"] as? String ?: "qtai-sj"),
                "systemPrompt" to (row["system_prompt"] as? String ?: ""),
                "welcome" to (row["welcome"] as? String ?: ""),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0)
            )
        }

    fun getQqBotById(id: Long): Map<String, Any?>? =
        query("SELECT * FROM qq_bots WHERE id=?", id).firstOrNull()?.let { row ->
            mapOf(
                "id" to ((row["id"] as Number).toLong()),
                "appid" to (row["appid"] as? String ?: ""),
                "token" to (row["token"] as? String ?: ""),
                "appSecret" to (row["app_secret"] as? String ?: ""),
                "useSandbox" to ((row["use_sandbox"] as? Number)?.toInt() == 1),
                "name" to (row["name"] as? String ?: ""),
                "botOpenid" to (row["bot_openid"] as? String ?: ""),
                "enabled" to ((row["enabled"] as? Number)?.toInt() == 1),
                "aiModel" to (row["ai_model"] as? String ?: "qtai-sj"),
                "systemPrompt" to (row["system_prompt"] as? String ?: ""),
                "welcome" to (row["welcome"] as? String ?: "")
            )
        }

    fun getQqBotByAppid(appid: String): Map<String, Any?>? =
        query("SELECT * FROM qq_bots WHERE appid=?", appid).firstOrNull()?.let { row ->
            mapOf(
                "id" to ((row["id"] as Number).toLong()),
                "appid" to (row["appid"] as? String ?: ""),
                "token" to (row["token"] as? String ?: ""),
                "appSecret" to (row["app_secret"] as? String ?: ""),
                "useSandbox" to ((row["use_sandbox"] as? Number)?.toInt() == 1),
                "name" to (row["name"] as? String ?: ""),
                "botOpenid" to (row["bot_openid"] as? String ?: ""),
                "enabled" to ((row["enabled"] as? Number)?.toInt() == 1),
                "aiModel" to (row["ai_model"] as? String ?: "qtai-sj"),
                "systemPrompt" to (row["system_prompt"] as? String ?: ""),
                "welcome" to (row["welcome"] as? String ?: "")
            )
        }

    /** 新增或更新（appid 为主键）。返回 bot id。 */
    fun upsertQqBot(appid: String, token: String, appSecret: String, useSandbox: Boolean, name: String, enabled: Boolean,
                    aiModel: String, systemPrompt: String, welcome: String): Long {
        val existing = queryOne("SELECT id FROM qq_bots WHERE appid=?", appid)
        if (existing != null) {
            stmt(
                "UPDATE qq_bots SET token=?, app_secret=?, use_sandbox=?, name=?, enabled=?, ai_model=?, system_prompt=?, welcome=? WHERE appid=?",
                token, appSecret, if (useSandbox) 1 else 0, name, if (enabled) 1 else 0, aiModel, systemPrompt, welcome, appid
            )
            return existing
        }
        stmt(
            "INSERT INTO qq_bots (appid,token,app_secret,use_sandbox,name,enabled,ai_model,system_prompt,welcome,created_at) VALUES (?,?,?,?,?,?,?,?,?,?)",
            appid, token, appSecret, if (useSandbox) 1 else 0, name, if (enabled) 1 else 0, aiModel, systemPrompt, welcome, System.currentTimeMillis()
        )
        return queryOne("SELECT id FROM qq_bots WHERE appid=?", appid) ?: 0
    }

    fun updateQqBotOpenid(id: Long, botOpenid: String) {
        if (id <= 0 || botOpenid.isBlank()) return
        try { stmt("UPDATE qq_bots SET bot_openid=? WHERE id=?", botOpenid, id) }
        catch (e: Exception) { System.err.println("[DB] updateQqBotOpenid 失败: ${e.message}") }
    }

    fun deleteQqBot(id: Long) {
        stmt("DELETE FROM qq_bots WHERE id=?", id)
    }

    // ============ 技能库 ============
    fun getSkills(ownerId: Long = 0): List<Map<String, Any?>> =
        query("SELECT * FROM skills WHERE owner_id=? OR owner_id=0 ORDER BY id", ownerId).map { row ->
            mapOf(
                "id" to ((row["id"] as Number).toLong()),
                "name" to (row["name"] as? String ?: ""),
                "trigger" to (row["trigger"] as? String ?: ""),
                "matchType" to (row["match_type"] as? String ?: "exact"),
                "action" to (row["action"] as? String ?: "skill"),
                "content" to (row["content"] as? String ?: ""),
                "enabled" to ((row["enabled"] as? Number)?.toInt() == 1),
                "ownerId" to ((row["owner_id"] as? Number)?.toLong() ?: 0),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0)
            )
        }
    fun saveSkill(id: Long?, name: String, trigger: String, matchType: String, action: String, content: String, enabled: Boolean, ownerId: Long): Long {
        if (id != null) {
            // v48：只传 enabled 时（启停切换）保留原 name/trigger/action/content
            val cur = queryOne("SELECT COUNT(*) FROM skills WHERE id=?", id) ?: 0
            if (cur > 0) {
                val curRow = query("SELECT * FROM skills WHERE id=?", id).firstOrNull()
                val finalName = name.ifBlank { (curRow?.get("name") as? String) ?: "" }
                val finalTrigger = trigger.ifBlank { (curRow?.get("trigger") as? String) ?: "" }
                val finalMatch = if (matchType.isBlank()) (curRow?.get("match_type") as? String ?: "exact") else matchType
                val finalAction = action.ifBlank { (curRow?.get("action") as? String) ?: "skill" }
                val finalContent = if (content.isBlank()) (curRow?.get("content") as? String) ?: "" else content
                stmt("UPDATE skills SET name=?, trigger=?, match_type=?, action=?, content=?, enabled=? WHERE id=?",
                    finalName, finalTrigger, finalMatch, finalAction, finalContent, if (enabled) 1 else 0, id)
                return id
            }
        }
        stmt("INSERT INTO skills (name,trigger,match_type,action,content,enabled,owner_id,created_at) VALUES (?,?,?,?,?,?,?,?)",
            name, trigger, matchType, action, content, if (enabled) 1 else 0, ownerId, System.currentTimeMillis())
        return queryOne("SELECT id FROM skills ORDER BY id DESC LIMIT 1") ?: 0
    }
    fun deleteSkill(id: Long) { stmt("DELETE FROM skills WHERE id=?", id) }

    // ============ MCP 服务器 ============
    fun getMcpConfigs(): List<Map<String, Any?>> =
        query("SELECT * FROM mcp_configs ORDER BY id").map { row ->
            mapOf(
                "id" to ((row["id"] as Number).toLong()),
                "name" to (row["name"] as? String ?: ""),
                "serverType" to (row["server_type"] as? String ?: "http"),
                "url" to (row["url"] as? String ?: ""),
                "authToken" to (row["auth_token"] as? String ?: ""),
                "enabled" to ((row["enabled"] as? Number)?.toInt() == 1),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0)
            )
        }
    fun saveMcpConfig(id: Long?, name: String, serverType: String, url: String, authToken: String, enabled: Boolean): Long {
        if (id != null) {
            stmt("UPDATE mcp_configs SET name=?, server_type=?, url=?, auth_token=?, enabled=? WHERE id=?",
                name, serverType, url, authToken, if (enabled) 1 else 0, id)
            return id
        }
        stmt("INSERT INTO mcp_configs (name,server_type,url,auth_token,enabled,created_at) VALUES (?,?,?,?,?,?)",
            name, serverType, url, authToken, if (enabled) 1 else 0, System.currentTimeMillis())
        return queryOne("SELECT id FROM mcp_configs ORDER BY id DESC LIMIT 1") ?: 0
    }
    fun deleteMcpConfig(id: Long) { stmt("DELETE FROM mcp_configs WHERE id=?", id) }

    // ============ ★ v1.318.13 MCP 授权令牌（6 位账号授权码） ============

    /** 生成（或复用）某用户的 MCP 授权码：6 位数字，全局唯一，返回码字符串 */
    fun ensureMcpToken(ownerId: Long, label: String = ""): String {
        // 已有可用码且启用 → 直接复用（避免每次点都换码，外部 Agent 配置不用反复改）
        val exist = query(
            "SELECT code FROM mcp_tokens WHERE owner_id=? AND enabled=1 ORDER BY created_at LIMIT 1", ownerId
        ).firstOrNull()?.get("code") as? String
        if (!exist.isNullOrBlank()) {
            if (label.isNotBlank()) stmt("UPDATE mcp_tokens SET label=? WHERE code=?", label, exist)
            return exist
        }
        // 生成 6 位唯一码（最多重试 20 次防碰撞）
        var code = ""
        var tries = 0
        while (tries < 20) {
            code = (100000 + (Math.random() * 900000).toInt()).toString()
            val dup = queryOne("SELECT COUNT(*) FROM mcp_tokens WHERE code=?", code) ?: 0L
            if (dup == 0L) break
            tries++
        }
        stmt(
            "INSERT INTO mcp_tokens (code, owner_id, label, enabled, last_used_at, created_at) VALUES (?,?,?,?,?,?)",
            code, ownerId, label, 1, 0L, System.currentTimeMillis()
        )
        return code
    }

    /** 列出某用户的全部 MCP 授权码（管理员传 0 = 看全部） */
    fun getMcpTokens(ownerId: Long = 0): List<Map<String, Any?>> {
        val sql = if (ownerId > 0) "SELECT * FROM mcp_tokens WHERE owner_id=? ORDER BY created_at DESC"
        else "SELECT * FROM mcp_tokens ORDER BY created_at DESC"
        val rows = if (ownerId > 0) query(sql, ownerId) else query(sql)
        return rows.map { row ->
            mapOf(
                "code" to (row["code"] as? String ?: ""),
                "ownerId" to ((row["owner_id"] as? Number)?.toLong() ?: 0L),
                "label" to (row["label"] as? String ?: ""),
                "enabled" to (((row["enabled"] as? Number)?.toInt() ?: 0) == 1),
                "lastUsedAt" to ((row["last_used_at"] as? Number)?.toLong() ?: 0L),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0L)
            )
        }
    }

    /**
     * ★ v1.318.13 用 6 位授权码换身份。
     * 返回 Triple(userId, isAdmin, label)；码不存在/已停用返回 null。
     * 命中后写 last_used_at（供后台看到「谁在用」）。
     */
    fun resolveMcpToken(code: String): Triple<Long, Boolean, String>? {
        val c = code.trim()
        if (c.length != 6 || !c.all { it.isDigit() }) return null
        val row = query("SELECT * FROM mcp_tokens WHERE code=? AND enabled=1", c).firstOrNull() ?: return null
        val ownerId = (row["owner_id"] as? Number)?.toLong() ?: 0L
        if (ownerId <= 0) return null
        val u = getUserById(ownerId) ?: return null
        runCatching { stmt("UPDATE mcp_tokens SET last_used_at=? WHERE code=?", System.currentTimeMillis(), c) }
        return Triple(u.id, u.role == "admin", (row["label"] as? String ?: ""))
    }

    /** 停用/启用某个授权码（管理员） */
    fun setMcpTokenEnabled(code: String, enabled: Boolean) {
        stmt("UPDATE mcp_tokens SET enabled=? WHERE code=?", if (enabled) 1 else 0, code.trim())
    }

    /** 删除某个授权码 */
    fun deleteMcpToken(code: String) { stmt("DELETE FROM mcp_tokens WHERE code=?", code.trim()) }

    /** 轮换：作废旧码并立刻生成新码 */
    fun rotateMcpToken(ownerId: Long, label: String = ""): String {
        stmt("DELETE FROM mcp_tokens WHERE owner_id=?", ownerId)
        return ensureMcpToken(ownerId, label)
    }

    // ============ ★ v1.318.15 代理配置（HTTP/HTTPS/SOCKS5 + 绑定服务商） ============

    fun getProxyProfiles(): List<Map<String, Any?>> =
        query("SELECT * FROM proxy_profiles ORDER BY id").map { row ->
            mapOf(
                "id" to ((row["id"] as Number).toLong()),
                "name" to (row["name"] as? String ?: ""),
                "type" to (row["type"] as? String ?: "HTTP"),
                "host" to (row["host"] as? String ?: ""),
                "port" to ((row["port"] as? Number)?.toInt() ?: 0),
                "username" to (row["username"] as? String ?: ""),
                // 密码不外泄：只回传是否已设置
                "hasPassword" to !(row["password"] as? String ?: "").isNullOrBlank(),
                "enabled" to ((row["enabled"] as? Number)?.toInt() == 1),
                "bindProviders" to (row["bind_providers"] as? String ?: ""),
                "remark" to (row["remark"] as? String ?: ""),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0)
            )
        }

    /** 新增/编辑代理。password 传 "__KEEP__" 表示保持原密码不变（编辑时没重填密码） */
    fun saveProxyProfile(
        id: Long?, name: String, type: String, host: String, port: Int,
        username: String, password: String, enabled: Boolean, bindProviders: String, remark: String
    ): Long {
        val now = System.currentTimeMillis()
        if (id != null && id > 0) {
            if (password == "__KEEP__") {
                stmt(
                    "UPDATE proxy_profiles SET name=?, type=?, host=?, port=?, username=?, enabled=?, bind_providers=?, remark=? WHERE id=?",
                    name, type, host, port, username, if (enabled) 1 else 0, bindProviders, remark, id
                )
            } else {
                stmt(
                    "UPDATE proxy_profiles SET name=?, type=?, host=?, port=?, username=?, password=?, enabled=?, bind_providers=?, remark=? WHERE id=?",
                    name, type, host, port, username, password, if (enabled) 1 else 0, bindProviders, remark, id
                )
            }
            return id
        }
        stmt(
            "INSERT INTO proxy_profiles (name,type,host,port,username,password,enabled,bind_providers,remark,created_at) VALUES (?,?,?,?,?,?,?,?,?,?)",
            name, type, host, port, username, password, if (enabled) 1 else 0, bindProviders, remark, now
        )
        return queryOne("SELECT id FROM proxy_profiles ORDER BY id DESC LIMIT 1") ?: 0
    }

    fun deleteProxyProfile(id: Long) { stmt("DELETE FROM proxy_profiles WHERE id=?", id) }
    fun setProxyProfileEnabled(id: Long, enabled: Boolean) {
        stmt("UPDATE proxy_profiles SET enabled=? WHERE id=?", if (enabled) 1 else 0, id)
    }

    /** 按服务商 id 找命中的代理（enabled=1 且 bind_providers 含该 id，按 id 升序第一个） */
    fun findProxyForProvider(providerId: Long): Map<String, Any?>? {
        if (providerId <= 0) return null
        val rows = query("SELECT * FROM proxy_profiles WHERE enabled=1 ORDER BY id")
        for (row in rows) {
            val bind = (row["bind_providers"] as? String ?: "")
            val ids = bind.split(",", " ").mapNotNull { it.trim().toLongOrNull() }
            if (ids.contains(providerId)) return row
        }
        return null
    }

    /** 取单个代理的原始行（含明文密码，仅供服务端内部使用，禁止直接返回给前端） */
    fun getProxyProfileRaw(id: Long): Map<String, Any?>? =
        query("SELECT * FROM proxy_profiles WHERE id=?", id).firstOrNull()


    // ============ 工作流（可做任何事） ============
    fun getWorkflows(ownerId: Long = 0): List<Map<String, Any?>> =
        query("SELECT * FROM workflows WHERE owner_id=? OR owner_id=0 ORDER BY id", ownerId).map { row ->
            mapOf(
                "id" to ((row["id"] as Number).toLong()),
                "name" to (row["name"] as? String ?: ""),
                "description" to (row["description"] as? String ?: ""),
                "triggerType" to (row["trigger_type"] as? String ?: "manual"),
                "triggerText" to (row["trigger_text"] as? String ?: ""),
                "steps" to (row["steps"] as? String ?: "[]"),
                "enabled" to ((row["enabled"] as? Number)?.toInt() == 1),
                "ownerId" to ((row["owner_id"] as? Number)?.toLong() ?: 0),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0),
                "updatedAt" to ((row["updated_at"] as? Number)?.toLong() ?: 0)
            )
        }
    fun saveWorkflow(id: Long?, name: String, description: String, triggerType: String, triggerText: String, steps: String, enabled: Boolean, ownerId: Long): Long {
        val now = System.currentTimeMillis()
        if (id != null) {
            stmt("UPDATE workflows SET name=?, description=?, trigger_type=?, trigger_text=?, steps=?, enabled=?, updated_at=? WHERE id=?",
                name, description, triggerType, triggerText, steps, if (enabled) 1 else 0, now, id)
            return id
        }
        stmt("INSERT INTO workflows (name,description,trigger_type,trigger_text,steps,enabled,owner_id,created_at,updated_at) VALUES (?,?,?,?,?,?,?,?,?)",
            name, description, triggerType, triggerText, steps, if (enabled) 1 else 0, ownerId, now, now)
        return queryOne("SELECT id FROM workflows ORDER BY id DESC LIMIT 1") ?: 0
    }
    fun deleteWorkflow(id: Long) { stmt("DELETE FROM workflows WHERE id=?", id) }

    // ============ 群级自动化（单群独立：提醒/定时任务） ============
    fun getGroupAutomation(groupOpenid: String? = null): List<Map<String, Any?>> {
        val rows = if (groupOpenid.isNullOrBlank())
            query("SELECT * FROM qq_group_automation ORDER BY id")
        else
            query("SELECT * FROM qq_group_automation WHERE group_openid=? ORDER BY id", groupOpenid)
        return rows.map { row ->
            mapOf(
                "id" to ((row["id"] as Number).toLong()),
                "groupOpenid" to (row["group_openid"] as? String ?: ""),
                "name" to (row["name"] as? String ?: ""),
                "type" to (row["type"] as? String ?: "reminder"),
                "content" to (row["content"] as? String ?: ""),
                "cron" to (row["cron"] as? String ?: ""),
                "enabled" to ((row["enabled"] as? Number)?.toInt() == 1),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0)
            )
        }
    }
    fun saveGroupAutomation(id: Long?, groupOpenid: String, name: String, type: String, content: String, cron: String, enabled: Boolean): Long {
        if (id != null) {
            stmt("UPDATE qq_group_automation SET group_openid=?, name=?, type=?, content=?, cron=?, enabled=? WHERE id=?",
                groupOpenid, name, type, content, cron, if (enabled) 1 else 0, id)
            return id
        }
        stmt("INSERT INTO qq_group_automation (group_openid,name,type,content,cron,enabled,created_at) VALUES (?,?,?,?,?,?,?)",
            groupOpenid, name, type, content, cron, if (enabled) 1 else 0, System.currentTimeMillis())
        return queryOne("SELECT id FROM qq_group_automation ORDER BY id DESC LIMIT 1") ?: 0
    }
    fun deleteGroupAutomation(id: Long) { stmt("DELETE FROM qq_group_automation WHERE id=?", id) }

    fun setQqBotEnabled(id: Long, enabled: Boolean) {
        stmt("UPDATE qq_bots SET enabled=? WHERE id=?", if (enabled) 1 else 0, id)
    }

    fun getQqGroups(): List<Map<String, Any?>> =
        query("SELECT * FROM qq_groups ORDER BY id DESC").map { row ->
            mapOf(
                "id" to ((row["id"] as Number).toLong()),
                "groupOpenid" to (row["group_openid"] as? String ?: ""),
                "botAppid" to (row["bot_appid"] as? String ?: ""),
                "aiEnabled" to ((row["ai_enabled"] as? Number)?.toInt() == 1),
                "welcomeEnabled" to ((row["welcome_enabled"] as? Number)?.toInt() == 1),
                "greeting" to (row["greeting"] as? String ?: ""),
                // ★ v1.166 补全群配置字段：群名称/群专属提示词/群管开关 让前端能显示和编辑
                "groupName" to (row["group_name"] as? String ?: ""),
                "groupPrompt" to (row["group_prompt"] as? String ?: ""),
                "adminMute" to ((row["admin_mute"] as? Number)?.toInt() == 1),
                "adminKick" to ((row["admin_kick"] as? Number)?.toInt() == 1),
                "adminManage" to ((row["admin_manage"] as? Number)?.toInt() == 1),
                "cardMode" to ((row["card_mode"] as? Number)?.toInt() == 1)
            )
        }

    fun getQqGroupConfig(groupOpenid: String): Map<String, Any?>? =
        query("SELECT * FROM qq_groups WHERE group_openid=?", groupOpenid).firstOrNull()?.let { row ->
            mapOf(
                "groupOpenid" to (row["group_openid"] as? String ?: ""),
                "botAppid" to (row["bot_appid"] as? String ?: ""),
                "aiEnabled" to ((row["ai_enabled"] as? Number)?.toInt() == 1),
                "welcomeEnabled" to ((row["welcome_enabled"] as? Number)?.toInt() == 1),
                "greeting" to (row["greeting"] as? String ?: ""),
                "groupName" to (row["group_name"] as? String ?: ""),
                "groupPrompt" to (row["group_prompt"] as? String ?: ""),
                "adminMute" to ((row["admin_mute"] as? Number)?.toInt() == 1),
                "adminKick" to ((row["admin_kick"] as? Number)?.toInt() == 1),
                "adminManage" to ((row["admin_manage"] as? Number)?.toInt() == 1),
                "cardMode" to ((row["card_mode"] as? Number)?.toInt() == 1)
            )
        }

    /** ★ v1.166 最近活跃的 QQ 群（窗口期内有过用户消息且 AI 开启，用于智能体主动活跃） */
    fun getActiveQqGroups(windowMs: Long, limit: Int = 5): List<Map<String, Any?>> =
        runCatching {
            val cutoff = System.currentTimeMillis() - windowMs
            query(
                "SELECT g.group_openid, g.group_name, g.ai_enabled FROM qq_groups g " +
                    "WHERE g.ai_enabled=1 AND EXISTS (SELECT 1 FROM qq_logs l WHERE l.group_openid=g.group_openid AND l.created_at>?) " +
                    "ORDER BY (SELECT MAX(l.created_at) FROM qq_logs l WHERE l.group_openid=g.group_openid) DESC LIMIT $limit",
                cutoff
            ).map { row ->
                mapOf(
                    "groupOpenid" to (row["group_openid"] as? String ?: ""),
                    "groupName" to (row["group_name"] as? String ?: ""),
                    "aiEnabled" to ((row["ai_enabled"] as? Number)?.toInt() == 1)
                )
            }
        }.getOrElse { emptyList() }

    /** ★ v1.166 最近活跃的微信用户（窗口期内有过消息，用于智能体主动活跃） */
    fun getActiveWxUsers(windowMs: Long, limit: Int = 5): List<Map<String, Any?>> =
        runCatching {
            val cutoff = System.currentTimeMillis() - windowMs
            query(
                "SELECT DISTINCT wx_openid FROM weixin_logs WHERE created_at>? ORDER BY MAX(created_at) DESC LIMIT $limit",
                cutoff
            ).map { row ->
                mapOf("openid" to (row["wx_openid"] as? String ?: ""))
            }
        }.getOrElse { emptyList() }

    /** 记录/更新一个已知群（收到消息时自动落库）。 */
    fun touchQqGroup(groupOpenid: String, botAppid: String) {
        val exists = queryOne("SELECT COUNT(*) FROM qq_groups WHERE group_openid=?", groupOpenid) ?: 0
        if (exists == 0L) {
            stmt(
                "INSERT INTO qq_groups (group_openid,bot_appid,created_at) VALUES (?,?,?)",
                groupOpenid, botAppid, System.currentTimeMillis()
            )
        } else if (botAppid.isNotBlank()) {
            stmt("UPDATE qq_groups SET bot_appid=? WHERE group_openid=?", botAppid, groupOpenid)
        }
    }

    fun updateQqGroup(groupOpenid: String, aiEnabled: Boolean?, welcomeEnabled: Boolean?, greeting: String?, adminMute: Boolean?, adminKick: Boolean?, adminManage: Boolean?, groupName: String?, groupPrompt: String? = null, cardMode: Boolean? = null) {
        touchQqGroup(groupOpenid, "")
        aiEnabled?.let { stmt("UPDATE qq_groups SET ai_enabled=? WHERE group_openid=?", if (it) 1 else 0, groupOpenid) }
        welcomeEnabled?.let { stmt("UPDATE qq_groups SET welcome_enabled=? WHERE group_openid=?", if (it) 1 else 0, groupOpenid) }
        greeting?.let { stmt("UPDATE qq_groups SET greeting=? WHERE group_openid=?", it, groupOpenid) }
        adminMute?.let { stmt("UPDATE qq_groups SET admin_mute=? WHERE group_openid=?", if (it) 1 else 0, groupOpenid) }
        adminKick?.let { stmt("UPDATE qq_groups SET admin_kick=? WHERE group_openid=?", if (it) 1 else 0, groupOpenid) }
        adminManage?.let { stmt("UPDATE qq_groups SET admin_manage=? WHERE group_openid=?", if (it) 1 else 0, groupOpenid) }
        groupName?.let { stmt("UPDATE qq_groups SET group_name=? WHERE group_openid=?", it, groupOpenid) }
        groupPrompt?.let { stmt("UPDATE qq_groups SET group_prompt=? WHERE group_openid=?", it, groupOpenid) }
        cardMode?.let { stmt("UPDATE qq_groups SET card_mode=? WHERE group_openid=?", if (it) 1 else 0, groupOpenid) }
}

    /** 删除群配置（同时清空该群下用户记录） */
    fun deleteQqGroup(groupOpenid: String) {
        stmt("DELETE FROM qq_user_bindings WHERE group_openid=?", groupOpenid)
        stmt("DELETE FROM qq_group_automation WHERE group_openid=?", groupOpenid)
        stmt("DELETE FROM qq_groups WHERE group_openid=?", groupOpenid)
    }

    // ============ QQ 用户绑定（回退群隔离：同一 openid 全局唯一） ============

    /** 删除单个用户记录 */
    fun deleteQqUser(openid: String) {
        stmt("DELETE FROM qq_user_bindings WHERE qq_openid=?", openid)
    }

    /** 收到消息时登记/累计（回退群隔离：同一 openid 全局唯一，群/私聊共享；qq_nick 存最近昵称） */
    fun touchQqUser(openid: String, groupOpenid: String = "", qqNick: String = "") {
        val exists = queryOne("SELECT COUNT(*) FROM qq_user_bindings WHERE qq_openid=?", openid) ?: 0
        val now = System.currentTimeMillis()
        if (exists == 0L) {
            stmt("INSERT INTO qq_user_bindings (qq_openid,group_openid,qq_nick,total_messages,last_active_at,created_at) VALUES (?,?,?,?,?,?)",
                openid, groupOpenid, qqNick, 1, now, now)
        } else {
            stmt("UPDATE qq_user_bindings SET total_messages=total_messages+1, last_active_at=?, qq_nick=?, group_openid=? WHERE qq_openid=?",
                now, qqNick, groupOpenid, openid)
        }
    }

    /** 按群+openid查询用户（兼容：有群记录用群，否则回退全局） */
    fun getQqUserByGroup(openid: String, groupOpenid: String): Map<String, Any?>? =
        query("SELECT * FROM qq_user_bindings WHERE qq_openid=?", openid).firstOrNull()?.let { row ->
            mapOf(
                "openid" to (row["qq_openid"] as? String ?: ""),
                "groupOpenid" to (row["group_openid"] as? String ?: ""),
                "displayName" to (row["display_name"] as? String ?: ""),
                "qqNick" to (row["qq_nick"] as? String ?: ""),
                "persona" to (row["persona"] as? String ?: ""),
                "aiEnabled" to ((row["ai_enabled"] as? Number)?.toInt() == 1),
                "totalMessages" to ((row["total_messages"] as? Number)?.toLong() ?: 0),
                "lastActiveAt" to ((row["last_active_at"] as? Number)?.toLong() ?: 0),
                "permLevel" to ((row["perm_level"] as? Number)?.toInt() ?: 1),
                "permFlags" to (row["perm_flags"] as? String ?: "")
            )
        }

    /** 按群更新用户（备注修改：用户改自己的，管理员帮改） */
    fun updateQqUserByGroup(openid: String, groupOpenid: String = "", displayName: String? = null, persona: String? = null, aiEnabled: Boolean? = null) {
        touchQqUser(openid, groupOpenid)
        displayName?.let { stmt("UPDATE qq_user_bindings SET display_name=? WHERE qq_openid=? AND group_openid=?", it, openid, groupOpenid) }
        persona?.let { stmt("UPDATE qq_user_bindings SET persona=? WHERE qq_openid=? AND group_openid=?", it, openid, groupOpenid) }
        aiEnabled?.let { stmt("UPDATE qq_user_bindings SET ai_enabled=? WHERE qq_openid=? AND group_openid=?", if (it) 1 else 0, openid, groupOpenid) }
    }

    /** 按群更新用户权限 */
    fun setQqUserPermByGroup(openid: String, groupOpenid: String, level: Int, flags: String) {
        touchQqUser(openid, groupOpenid)
        stmt("UPDATE qq_user_bindings SET perm_level=?, perm_flags=? WHERE qq_openid=? AND group_openid=?", level.coerceIn(0, 4), flags, openid, groupOpenid)
    }

    // ============ QQ 插件/指令 ============

    fun getQqCommands(): List<Map<String, Any?>> =
        query("SELECT * FROM qq_commands ORDER BY priority DESC, id").map { row ->
            mapOf(
                "id" to ((row["id"] as Number).toLong()),
                "name" to (row["name"] as? String ?: ""),
                "trigger" to (row["trigger"] as? String ?: ""),
                "matchType" to (row["match_type"] as? String ?: "exact"),
                "action" to (row["action"] as? String ?: "reply"),
                "content" to (row["content"] as? String ?: ""),
                "enabled" to ((row["enabled"] as? Number)?.toInt() == 1),
                "cooldown" to ((row["cooldown"] as? Number)?.toInt() ?: 5),
                "priority" to ((row["priority"] as? Number)?.toInt() ?: 0)
            )
        }

    /** 运行时取启用的指令（按优先级）。 */
    fun getEnabledQqCommands(): List<Map<String, Any?>> =
        query("SELECT * FROM qq_commands WHERE enabled=1 ORDER BY priority DESC, id").map { row ->
            mapOf(
                "id" to ((row["id"] as Number).toLong()),
                "trigger" to (row["trigger"] as? String ?: ""),
                "matchType" to (row["match_type"] as? String ?: "exact"),
                "action" to (row["action"] as? String ?: "reply"),
                "content" to (row["content"] as? String ?: ""),
                "cooldown" to ((row["cooldown"] as? Number)?.toInt() ?: 5)
            )
        }

    fun upsertQqCommand(id: Long?, name: String, trigger: String, matchType: String,
                        action: String, content: String, enabled: Boolean, cooldown: Int, priority: Int): Long {
        if (id != null && id > 0) {
            stmt(
                "UPDATE qq_commands SET name=?,trigger=?,match_type=?,action=?,content=?,enabled=?,cooldown=?,priority=? WHERE id=?",
                name, trigger, matchType, action, content, if (enabled) 1 else 0, cooldown, priority, id
            )
            return id
        }
        stmt(
            "INSERT INTO qq_commands (name,trigger,match_type,action,content,enabled,cooldown,priority,created_at) VALUES (?,?,?,?,?,?,?,?,?)",
            name, trigger, matchType, action, content, if (enabled) 1 else 0, cooldown, priority, System.currentTimeMillis()
        )
        return queryOne("SELECT id FROM qq_commands ORDER BY id DESC LIMIT 1") ?: 0
    }

    fun deleteQqCommand(id: Long) { stmt("DELETE FROM qq_commands WHERE id=?", id) }

    // ============ QQ 插件包（压缩包安装） ============

    fun getQqPlugins(): List<Map<String, Any?>> =
        query("SELECT * FROM qq_plugins ORDER BY id DESC").map { row ->
            mapOf(
                "id" to ((row["id"] as Number).toLong()),
                "name" to (row["name"] as? String ?: ""),
                "description" to (row["description"] as? String ?: ""),
                "version" to (row["version"] as? String ?: "1.0.0"),
                "menu" to (row["menu"] as? String ?: ""),
                "author" to (row["author"] as? String ?: ""),
                "enabled" to ((row["enabled"] as? Number)?.toInt() == 1)
            )
        }

    fun getQqPluginByName(name: String): Map<String, Any?>? =
        query("SELECT * FROM qq_plugins WHERE name=?", name).firstOrNull()?.let { row ->
            mapOf(
                "id" to ((row["id"] as Number).toLong()),
                "name" to (row["name"] as? String ?: ""),
                "description" to (row["description"] as? String ?: ""),
                "version" to (row["version"] as? String ?: "1.0.0"),
                "menu" to (row["menu"] as? String ?: ""),
                "author" to (row["author"] as? String ?: ""),
                "enabled" to ((row["enabled"] as? Number)?.toInt() == 1)
            )
        }

    fun upsertQqPlugin(name: String, description: String, version: String, menu: String, author: String, enabled: Boolean = true): Long {
        val exists = queryOne("SELECT id FROM qq_plugins WHERE name=?", name) ?: 0
        if (exists > 0) {
            stmt("UPDATE qq_plugins SET description=?, version=?, menu=?, author=?, enabled=? WHERE name=?",
                description, version, menu, author, if (enabled) 1 else 0, name)
            return exists
        }
        stmt("INSERT INTO qq_plugins (name,description,version,menu,author,enabled,created_at) VALUES (?,?,?,?,?,?,?)",
            name, description, version, menu, author, if (enabled) 1 else 0, System.currentTimeMillis())
        return queryOne("SELECT id FROM qq_plugins WHERE name=?") ?: 0
    }

    fun deleteQqPlugin(name: String) { stmt("DELETE FROM qq_plugins WHERE name=?", name) }

    /** 插件启用/停用切换 */
    fun setQqPluginEnabled(name: String, enabled: Boolean) {
        stmt("UPDATE qq_plugins SET enabled=? WHERE name=?", if (enabled) 1 else 0, name)
    }

    /** 更新插件配置（标题/描述/版本/菜单/作者） */
    fun updateQqPluginConfig(name: String, description: String?, version: String?, menu: String?, author: String?) {
        val cur = getQqPluginByName(name) ?: return
        stmt("UPDATE qq_plugins SET description=?, version=?, menu=?, author=? WHERE name=?",
            description ?: (cur["description"] as? String ?: ""),
            version ?: (cur["version"] as? String ?: "1.0.0"),
            menu ?: (cur["menu"] as? String ?: ""),
            author ?: (cur["author"] as? String ?: ""),
            name)
    }

    // ============ QQ 用户绑定（独立隔离） ============

    fun getQqUser(openid: String): Map<String, Any?>? =
        query("SELECT * FROM qq_user_bindings WHERE qq_openid=?", openid).firstOrNull()?.let { row ->
            mapOf(
                "openid" to (row["qq_openid"] as? String ?: ""),
                "displayName" to (row["display_name"] as? String ?: ""),
                "persona" to (row["persona"] as? String ?: ""),
                "aiEnabled" to ((row["ai_enabled"] as? Number)?.toInt() == 1),
                "totalMessages" to ((row["total_messages"] as? Number)?.toLong() ?: 0),
                "lastActiveAt" to ((row["last_active_at"] as? Number)?.toLong() ?: 0),
                "permLevel" to ((row["perm_level"] as? Number)?.toInt() ?: 1),
                "permFlags" to (row["perm_flags"] as? String ?: ""),
                "boundUserId" to ((row["bound_user_id"] as? Number)?.toLong() ?: 0)
            )
        }

    // ============ QQ 绑定网关账号（v50：私发账号密码远程登录绑定） ============

    /** ★ v1.166 绑定 QQ openid 到网关账号 users.id（同时把历史 openid 记忆迁移进账号，避免「记忆没同步」） */
    fun setQqUserBound(openid: String, userId: Long) {
        val exists = queryOne("SELECT COUNT(*) FROM qq_user_bindings WHERE qq_openid=?", openid) ?: 0
        if (exists == 0L) {
            stmt("INSERT INTO qq_user_bindings (qq_openid,bound_user_id,created_at) VALUES (?,?,?)",
                openid, userId, System.currentTimeMillis())
        } else {
            stmt("UPDATE qq_user_bindings SET bound_user_id=? WHERE qq_openid=?", userId, openid)
        }
        // ★ v1.166 记忆迁移：把该 openid 历史记忆（qq:{openid}）迁进账号记忆，读账号记忆时不再丢历史
        runCatching {
            val oldMems = query("SELECT content, type, emotion, importance, timestamp FROM brain_memory WHERE tags=?", "qq:$openid")
            if (oldMems.isNotEmpty()) {
                for (m in oldMems) {
                    val c = (m["content"] as? String)?.trim().orEmpty()
                    if (c.isNotBlank()) {
                        stmt("INSERT INTO brain_memory (user_id,title,content,type,emotion,importance,timestamp,source,tags,model_id) VALUES (?,?,?,?,?,?,?,'qq_migrated','', '')",
                            userId, "QQ对话", c.take(500), (m["type"] as? String) ?: "short", (m["emotion"] as? String) ?: "neutral",
                            (m["importance"] as? Number)?.toInt() ?: 5, (m["timestamp"] as? Number)?.toLong() ?: System.currentTimeMillis())
                    }
                }
                stmt("DELETE FROM brain_memory WHERE tags=?", "qq:$openid")
            }
        }
    }

    /** 获取 QQ openid 绑定的网关账号 User（未绑定返回 null） */
    fun getQqBoundUser(openid: String): com.qitong.gateway.model.User? {
        val boundId = queryOne("SELECT bound_user_id FROM qq_user_bindings WHERE qq_openid=?", openid)?.toLong() ?: 0
        return if (boundId > 0) getUserById(boundId) else null
    }

    /** 解绑 QQ openid 的网关账号 */
    fun clearQqUserBound(openid: String) {
        stmt("UPDATE qq_user_bindings SET bound_user_id=0 WHERE qq_openid=?", openid)
    }

    /** 设置 QQ 用户权限（level: 0=禁止 1=查询 2=操作 3=管理 4=全部；flags: 细分权限逗号分隔） */
    fun setQqUserPerm(openid: String, level: Int, flags: String) {
        val exists = queryOne("SELECT COUNT(*) FROM qq_user_bindings WHERE qq_openid=?", openid) ?: 0
        if (exists == 0L) {
            stmt("INSERT INTO qq_user_bindings (qq_openid,perm_level,perm_flags,created_at) VALUES (?,?,?,?)",
                openid, level.coerceIn(0, 4), flags, System.currentTimeMillis())
        } else {
            stmt("UPDATE qq_user_bindings SET perm_level=?, perm_flags=? WHERE qq_openid=?", level.coerceIn(0, 4), flags, openid)
        }
    }
    fun getQqUserPerm(openid: String): Int {
        return (queryOne("SELECT perm_level FROM qq_user_bindings WHERE qq_openid=?", openid) as? Number)?.toInt() ?: 1
    }

    // ============ 微信 ilink 机器人（v69，对齐 QQ 结构） ============

    fun getWeixinBots(): List<WeixinBot> =
        query("SELECT * FROM weixin_bots ORDER BY id").map { row ->
            WeixinBot(
                id = (row["id"] as Number).toLong(),
                name = row["name"] as? String ?: "",
                botToken = row["bot_token"] as? String ?: "",
                ilinkBotId = row["ilink_bot_id"] as? String ?: "",
                enabled = (row["enabled"] as? Number)?.toInt() != 0,
                aiModel = row["ai_model"] as? String ?: "qtai-sj",
                systemPrompt = row["system_prompt"] as? String ?: "",
                createdAt = (row["created_at"] as? Number)?.toLong() ?: 0L
            )
        }

    fun getWeixinBotById(id: Long): WeixinBot? =
        query("SELECT * FROM weixin_bots WHERE id=?", id).firstOrNull()?.let { row ->
            WeixinBot(
                id = (row["id"] as Number).toLong(),
                name = row["name"] as? String ?: "",
                botToken = row["bot_token"] as? String ?: "",
                ilinkBotId = row["ilink_bot_id"] as? String ?: "",
                enabled = (row["enabled"] as? Number)?.toInt() != 0,
                aiModel = row["ai_model"] as? String ?: "qtai-sj",
                systemPrompt = row["system_prompt"] as? String ?: "",
                createdAt = (row["created_at"] as? Number)?.toLong() ?: 0L
            )
        }

    fun saveWeixinBot(b: WeixinBot) {
        if (b.id > 0) {
            stmt("UPDATE weixin_bots SET name=?, bot_token=?, ilink_bot_id=?, enabled=?, ai_model=?, system_prompt=? WHERE id=?",
                b.name, b.botToken, b.ilinkBotId, if (b.enabled) 1 else 0, b.aiModel, b.systemPrompt, b.id)
        } else {
            stmt("INSERT INTO weixin_bots (name,bot_token,ilink_bot_id,enabled,ai_model,system_prompt,created_at) VALUES (?,?,?,?,?,?,?)",
                b.name, b.botToken, b.ilinkBotId, if (b.enabled) 1 else 0, b.aiModel, b.systemPrompt, System.currentTimeMillis())
        }
    }

    fun deleteWeixinBot(id: Long) { stmt("DELETE FROM weixin_bots WHERE id=?", id) }

    // ============ ★ v1.193 微信公众号（webhook 回调模式） ============

    /** 全部公众号 */
    fun getMpBots(): List<Map<String, Any?>> =
        query("SELECT * FROM mp_bots ORDER BY id").map { row ->
            mapOf(
                "id" to (row["id"] as Number).toLong(),
                "name" to (row["name"] as? String ?: ""),
                "appid" to (row["appid"] as? String ?: ""),
                "appSecret" to (row["app_secret"] as? String ?: ""),
                "token" to (row["token"] as? String ?: ""),
                "encodingAesKey" to (row["encoding_aes_key"] as? String ?: ""),
                "encryptMode" to (row["encrypt_mode"] as? String ?: "plain"),
                "enabled" to ((row["enabled"] as? Number)?.toInt() != 0),
                "aiModel" to (row["ai_model"] as? String ?: "qtai-sj"),
                "systemPrompt" to (row["system_prompt"] as? String ?: ""),
                "welcome" to (row["welcome"] as? String ?: ""),
                "aiEnabled" to ((row["ai_enabled"] as? Number)?.toInt() != 0),
                "keywordEnabled" to ((row["keyword_enabled"] as? Number)?.toInt() != 0),
                "defaultReply" to (row["default_reply"] as? String ?: ""),
                "bindAccountId" to ((row["bind_account_id"] as? Number)?.toLong() ?: 0L),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0L)
            )
        }

    fun getMpBotById(id: Long): Map<String, Any?>? =
        query("SELECT * FROM mp_bots WHERE id=?", id).firstOrNull()?.let { row ->
            mapOf(
                "id" to (row["id"] as Number).toLong(),
                "name" to (row["name"] as? String ?: ""),
                "appid" to (row["appid"] as? String ?: ""),
                "appSecret" to (row["app_secret"] as? String ?: ""),
                "token" to (row["token"] as? String ?: ""),
                "encodingAesKey" to (row["encoding_aes_key"] as? String ?: ""),
                "encryptMode" to (row["encrypt_mode"] as? String ?: "plain"),
                "enabled" to ((row["enabled"] as? Number)?.toInt() != 0),
                "aiModel" to (row["ai_model"] as? String ?: "qtai-sj"),
                "systemPrompt" to (row["system_prompt"] as? String ?: ""),
                "welcome" to (row["welcome"] as? String ?: ""),
                "aiEnabled" to ((row["ai_enabled"] as? Number)?.toInt() != 0),
                "keywordEnabled" to ((row["keyword_enabled"] as? Number)?.toInt() != 0),
                "defaultReply" to (row["default_reply"] as? String ?: ""),
                "bindAccountId" to ((row["bind_account_id"] as? Number)?.toLong() ?: 0L),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0L)
            )
        }

    fun getMpBotByAppid(appid: String): Map<String, Any?>? =
        query("SELECT * FROM mp_bots WHERE appid=?", appid).firstOrNull()?.let { row ->
            mapOf(
                "id" to (row["id"] as Number).toLong(),
                "name" to (row["name"] as? String ?: ""),
                "appid" to (row["appid"] as? String ?: ""),
                "appSecret" to (row["app_secret"] as? String ?: ""),
                "token" to (row["token"] as? String ?: ""),
                "encodingAesKey" to (row["encoding_aes_key"] as? String ?: ""),
                "encryptMode" to (row["encrypt_mode"] as? String ?: "plain"),
                "enabled" to ((row["enabled"] as? Number)?.toInt() != 0),
                "aiModel" to (row["ai_model"] as? String ?: "qtai-sj"),
                "systemPrompt" to (row["system_prompt"] as? String ?: ""),
                "welcome" to (row["welcome"] as? String ?: ""),
                "aiEnabled" to ((row["ai_enabled"] as? Number)?.toInt() != 0),
                "keywordEnabled" to ((row["keyword_enabled"] as? Number)?.toInt() != 0),
                "defaultReply" to (row["default_reply"] as? String ?: ""),
                "bindAccountId" to ((row["bind_account_id"] as? Number)?.toLong() ?: 0L),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0L)
            )
        }

    /** 保存公众号（id>0 更新；else 新建） */
    fun saveMpBot(m: Map<String, Any?>): Long {
        val id = (m["id"] as? Number)?.toLong() ?: 0L
        if (id > 0) {
            stmt(
                "UPDATE mp_bots SET name=?, appid=?, app_secret=?, token=?, encoding_aes_key=?, encrypt_mode=?, enabled=?, ai_model=?, system_prompt=?, welcome=?, ai_enabled=?, keyword_enabled=?, default_reply=?, bind_account_id=? WHERE id=?",
                m["name"] ?: "", m["appid"] ?: "", m["appSecret"] ?: "", m["token"] ?: "", m["encodingAesKey"] ?: "",
                m["encryptMode"] ?: "plain", if ((m["enabled"] as? Boolean) ?: true) 1 else 0,
                m["aiModel"] ?: "qtai-sj", m["systemPrompt"] ?: "", m["welcome"] ?: "",
                if ((m["aiEnabled"] as? Boolean) ?: true) 1 else 0, if ((m["keywordEnabled"] as? Boolean) ?: true) 1 else 0,
                m["defaultReply"] ?: "", (m["bindAccountId"] as? Number)?.toLong() ?: 0L, id
            )
            return id
        } else {
            stmt(
                "INSERT INTO mp_bots (name,appid,app_secret,token,encoding_aes_key,encrypt_mode,enabled,ai_model,system_prompt,welcome,ai_enabled,keyword_enabled,default_reply,bind_account_id,created_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                m["name"] ?: "", m["appid"] ?: "", m["appSecret"] ?: "", m["token"] ?: "", m["encodingAesKey"] ?: "",
                m["encryptMode"] ?: "plain", if ((m["enabled"] as? Boolean) ?: true) 1 else 0,
                m["aiModel"] ?: "qtai-sj", m["systemPrompt"] ?: "", m["welcome"] ?: "",
                if ((m["aiEnabled"] as? Boolean) ?: true) 1 else 0, if ((m["keywordEnabled"] as? Boolean) ?: true) 1 else 0,
                m["defaultReply"] ?: "", (m["bindAccountId"] as? Number)?.toLong() ?: 0L, System.currentTimeMillis()
            )
            return lastInsertId()
        }
    }

    fun deleteMpBot(id: Long) {
        stmt("DELETE FROM mp_bots WHERE id=?", id)
        stmt("DELETE FROM mp_keywords WHERE bot_id=?", id)
        stmt("DELETE FROM mp_fans WHERE bot_id=?", id)
    }

    /** 公众号关键词规则 */
    fun getMpKeywords(botId: Long): List<Map<String, Any?>> =
        query("SELECT * FROM mp_keywords WHERE bot_id=? ORDER BY id", botId).map { row ->
            mapOf(
                "id" to (row["id"] as Number).toLong(),
                "botId" to botId,
                "trigger" to (row["trigger"] as? String ?: ""),
                "matchType" to (row["match_type"] as? String ?: "contains"),
                "action" to (row["action"] as? String ?: "reply"),
                "content" to (row["content"] as? String ?: ""),
                "enabled" to ((row["enabled"] as? Number)?.toInt() != 0),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0L)
            )
        }

    fun saveMpKeyword(k: Map<String, Any?>): Long {
        val id = (k["id"] as? Number)?.toLong() ?: 0L
        if (id > 0) {
            stmt("UPDATE mp_keywords SET trigger=?, match_type=?, action=?, content=?, enabled=? WHERE id=?",
                k["trigger"] ?: "", k["matchType"] ?: "contains", k["action"] ?: "reply", k["content"] ?: "",
                if ((k["enabled"] as? Boolean) ?: true) 1 else 0, id)
            return id
        } else {
            stmt("INSERT INTO mp_keywords (bot_id,trigger,match_type,action,content,enabled,created_at) VALUES (?,?,?,?,?,?,?)",
                (k["botId"] as? Number)?.toLong() ?: 0L, k["trigger"] ?: "", k["matchType"] ?: "contains", k["action"] ?: "reply", k["content"] ?: "",
                if ((k["enabled"] as? Boolean) ?: true) 1 else 0, System.currentTimeMillis())
            return lastInsertId()
        }
    }

    fun deleteMpKeyword(id: Long) { stmt("DELETE FROM mp_keywords WHERE id=?", id) }
    fun deleteMpKeywordsByBot(botId: Long) { stmt("DELETE FROM mp_keywords WHERE bot_id=?", botId) }

    /** 公众号粉丝（openid 绑定网关账号） */
    fun getMpFans(botId: Long): List<Map<String, Any?>> =
        query("SELECT * FROM mp_fans WHERE bot_id=? ORDER BY id DESC", botId).map { row ->
            mapOf(
                "id" to (row["id"] as Number).toLong(),
                "botId" to botId,
                "openid" to (row["openid"] as? String ?: ""),
                "displayName" to (row["display_name"] as? String ?: ""),
                "boundUserId" to ((row["bound_user_id"] as? Number)?.toLong() ?: 0L),
                "permLevel" to ((row["perm_level"] as? Number)?.toInt() ?: 1),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0L)
            )
        }

    fun setMpFanBound(botId: Long, openid: String, userId: Long) {
        val exists = queryOne("SELECT COUNT(*) FROM mp_fans WHERE bot_id=? AND openid=?", botId, openid) ?: 0
        if (exists == 0L) stmt("INSERT INTO mp_fans (bot_id,openid,bound_user_id,created_at) VALUES (?,?,?,?)", botId, openid, userId, System.currentTimeMillis())
        else stmt("UPDATE mp_fans SET bound_user_id=? WHERE bot_id=? AND openid=?", userId, botId, openid)
    }

    fun getMpFanBound(botId: Long, openid: String): Long =
        (queryOne("SELECT bound_user_id FROM mp_fans WHERE bot_id=? AND openid=?", botId, openid) as? Number)?.toLong() ?: 0L

    /** 公众号运行日志 */
    fun addMpLog(botId: Long, openid: String, type: String, content: String, latencyMs: Long = 0) {
        stmt("INSERT INTO mp_logs (bot_id,openid,type,content,latency_ms,created_at) VALUES (?,?,?,?,?,?)",
            botId, openid, type, content, latencyMs, System.currentTimeMillis())
        // 只保留最近 1000 条
        runCatching { stmt("DELETE FROM mp_logs WHERE id NOT IN (SELECT id FROM mp_logs ORDER BY id DESC LIMIT 1000)") }
    }

    fun getMpLogs(botId: Long = 0, limit: Int = 50): List<Map<String, Any?>> = run {
        val sql = if (botId > 0) "SELECT * FROM mp_logs WHERE bot_id=? ORDER BY id DESC LIMIT $limit" else "SELECT * FROM mp_logs ORDER BY id DESC LIMIT $limit"
        val rows = if (botId > 0) query(sql, botId) else query(sql)
        rows.map { row ->
            mapOf(
                "id" to (row["id"] as Number).toLong(),
                "botId" to ((row["bot_id"] as? Number)?.toLong() ?: 0L),
                "openid" to (row["openid"] as? String ?: ""),
                "type" to (row["type"] as? String ?: ""),
                "content" to (row["content"] as? String ?: ""),
                "latencyMs" to ((row["latency_ms"] as? Number)?.toLong() ?: 0L),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0L)
            )
        }
    }

    // ============ ★ v1.218 平台设置（QQ/微信/公众号 三渠道全局设置：AI开关/消息记录/主动问候/欢迎语） ============

    /** 读取某渠道平台设置（无则给默认值；gateway_config 存 JSON 字符串） */
    fun getPlatformSettings(channel: String): Map<String, Any?> {
        val raw = getConfig("bot_settings_$channel", "")
        if (raw.isNotBlank()) {
            return try {
                val o = org.json.JSONObject(raw)
                mapOf(
                    "channel" to channel,
                    "aiEnabled" to (o.optBoolean("aiEnabled", true)),
                    "msgRecord" to (o.optBoolean("msgRecord", true)),
                    "proactiveEnabled" to (o.optBoolean("proactiveEnabled", true)),
                    "groupJoin" to (o.optBoolean("groupJoin", false)),
                    "groupJoinProb" to (o.optInt("groupJoinProb", 8)),
                    // ★ v1.218 唤醒/回话设置（对齐一流智能体平台唤醒体系）
                    "atReply" to (o.optBoolean("atReply", true)),           // @机器人必回（群聊）
                    "wakePrefix" to (o.optString("wakePrefix", "")),        // 唤醒前缀，如「小桐」开头即触发（无需@）
                    "ignoreAtAll" to (o.optBoolean("ignoreAtAll", false)),  // 忽略@全体（防止全体消息误触发）
                    "ignoreSelf" to (o.optBoolean("ignoreSelf", false)),    // 忽略自己发送的消息
                    "c2cAuto" to (o.optBoolean("c2cAuto", true)),           // 私聊消息自动回复开关
                    "noPermReply" to (o.optBoolean("noPermReply", false)),  // 无权限时是否回复提示（对齐 no_permission_reply）
                    "quoteReply" to (o.optBoolean("quoteReply", true)),  // ★引用回复开关：被引用/回复时是否触发
                    // ★ v1.218 黑白名单 + 冷却参数化
                    "blacklist" to (o.optString("blacklist", "")),        // 黑名单（逗号分隔：关键词或openid，命中不回复）
                    "whitelist" to (o.optString("whitelist", "")),        // 白名单（逗号分隔：仅这些openid/关键词可触发，空=不限制）
                    "joinCooldownSec" to (o.optInt("joinCooldownSec", 20)), // 群聊插话冷却秒数
                    "replyFreqLimit" to (o.optInt("replyFreqLimit", 0)),  // 回复频率限制（每分钟最多N条，0=不限）
                    // ★ v1.218 群聊回复 @ 提问者本人（像真人点名回答，对齐一流智能体平台群聊体验）
                    "atAsker" to (o.optBoolean("atAsker", false)),          // ★ v1.223 群聊回复不再自动@提问者（默认关，可后台开启）
                    "welcome" to (o.optString("welcome", "")),
                    "aiModel" to (o.optString("aiModel", "")),
                    "systemPrompt" to (o.optString("systemPrompt", ""))
                )
            } catch (e: Exception) { defaultPlatformSettings(channel) }
        }
        return defaultPlatformSettings(channel)
    }

    private fun defaultPlatformSettings(channel: String): Map<String, Any?> = mapOf(
        "channel" to channel,
        "aiEnabled" to true,
        "msgRecord" to true,
        "proactiveEnabled" to true,
        "groupJoin" to false,
        "groupJoinProb" to 8,
        // ★ v1.218 唤醒/回话默认值（@必回默认开；其余默认安全值）
        "atReply" to true,
        "wakePrefix" to "",
        "ignoreAtAll" to false,
        "ignoreSelf" to false,
        "c2cAuto" to true,
        "noPermReply" to false,
        "quoteReply" to true,
        "blacklist" to "",
        "whitelist" to "",
        "joinCooldownSec" to 20,
        "replyFreqLimit" to 0,
        // ★ v1.223 群聊回复不再自动@提问者（默认关，可后台开启）
        "atAsker" to false,
        "welcome" to "",
        "aiModel" to "",
        "systemPrompt" to ""
    )

    /** 保存某渠道平台设置（只更新传入的非空键） */
    fun setPlatformSettings(channel: String, updates: Map<String, Any?>) {
        val cur = getPlatformSettings(channel)
        val next = org.json.JSONObject()
        next.put("aiEnabled", updates["aiEnabled"] as? Boolean ?: (cur["aiEnabled"] as? Boolean ?: true))
        next.put("msgRecord", updates["msgRecord"] as? Boolean ?: (cur["msgRecord"] as? Boolean ?: true))
        next.put("proactiveEnabled", updates["proactiveEnabled"] as? Boolean ?: (cur["proactiveEnabled"] as? Boolean ?: true))
        next.put("groupJoin", updates["groupJoin"] as? Boolean ?: (cur["groupJoin"] as? Boolean ?: false))
        next.put("groupJoinProb", updates["groupJoinProb"] as? Int ?: (cur["groupJoinProb"] as? Int ?: 8))
        // ★ v1.218 唤醒/回话字段
        next.put("atReply", updates["atReply"] as? Boolean ?: (cur["atReply"] as? Boolean ?: true))
        next.put("wakePrefix", (updates["wakePrefix"] as? String)?.takeIf { it.isNotBlank() } ?: (cur["wakePrefix"] as? String ?: ""))
        next.put("ignoreAtAll", updates["ignoreAtAll"] as? Boolean ?: (cur["ignoreAtAll"] as? Boolean ?: false))
        next.put("ignoreSelf", updates["ignoreSelf"] as? Boolean ?: (cur["ignoreSelf"] as? Boolean ?: false))
        next.put("c2cAuto", updates["c2cAuto"] as? Boolean ?: (cur["c2cAuto"] as? Boolean ?: true))
        next.put("noPermReply", updates["noPermReply"] as? Boolean ?: (cur["noPermReply"] as? Boolean ?: false))
        next.put("quoteReply", updates["quoteReply"] as? Boolean ?: (cur["quoteReply"] as? Boolean ?: true))
        next.put("blacklist", (updates["blacklist"] as? String)?.takeIf { it.isNotBlank() } ?: (cur["blacklist"] as? String ?: ""))
        next.put("whitelist", (updates["whitelist"] as? String)?.takeIf { it.isNotBlank() } ?: (cur["whitelist"] as? String ?: ""))
        next.put("joinCooldownSec", updates["joinCooldownSec"] as? Int ?: (cur["joinCooldownSec"] as? Int ?: 20))
        next.put("replyFreqLimit", updates["replyFreqLimit"] as? Int ?: (cur["replyFreqLimit"] as? Int ?: 0))
        next.put("atAsker", updates["atAsker"] as? Boolean ?: (cur["atAsker"] as? Boolean ?: true))
        next.put("welcome", (updates["welcome"] as? String)?.takeIf { it.isNotBlank() } ?: (cur["welcome"] as? String ?: ""))
        next.put("aiModel", (updates["aiModel"] as? String)?.takeIf { it.isNotBlank() } ?: (cur["aiModel"] as? String ?: ""))
        next.put("systemPrompt", (updates["systemPrompt"] as? String)?.takeIf { it.isNotBlank() } ?: (cur["systemPrompt"] as? String ?: ""))
        setConfig("bot_settings_$channel", next.toString())
    }

    // ============ ★ v1.218 统一消息记录中心（三渠道收发全量留存，后台可查可清） ============

    /** 保存一条平台消息记录（在/出站均可）；超 8000 条自动清最旧 */
    fun addPlatformMessage(channel: String, botId: Long, openid: String, groupOpenid: String, direction: String, content: String, model: String = "") {
        runCatching {
            if (content.isBlank()) return
            // 消息记录开关：关闭则不存（默认开）
            if (getConfig("bot_settings_$channel", "") == "{}") { /* 显式空对象=保持默认开 */ }
            val settings = getPlatformSettings(channel)
            if ((settings["msgRecord"] as? Boolean) ?: true) {
                stmt("INSERT INTO platform_messages (channel,bot_id,openid,group_openid,direction,content,model,created_at) VALUES (?,?,?,?,?,?,?,?)",
                    channel, botId, openid, groupOpenid, direction, content.take(2000), model.take(100), System.currentTimeMillis())
                runCatching { stmt("DELETE FROM platform_messages WHERE id NOT IN (SELECT id FROM platform_messages ORDER BY id DESC LIMIT 8000)") }
            }
        }
    }

    /** 查询消息记录（channel 空=全部；direction 空=全部；limit 默认 100） */
    fun getPlatformMessages(channel: String = "", direction: String = "", limit: Int = 100): List<Map<String, Any?>> {
        val sb = StringBuilder("SELECT * FROM platform_messages WHERE 1=1")
        val params = mutableListOf<Any>()
        if (channel.isNotBlank()) { sb.append(" AND channel=?"); params.add(channel) }
        if (direction.isNotBlank()) { sb.append(" AND direction=?"); params.add(direction) }
        sb.append(" ORDER BY id DESC LIMIT ?")
        params.add(limit.coerceIn(1, 500))
        return query(sb.toString(), *params.toTypedArray()).map { row ->
            mapOf(
                "id" to (row["id"] as Number).toLong(),
                "channel" to (row["channel"] as? String ?: ""),
                "botId" to ((row["bot_id"] as? Number)?.toLong() ?: 0L),
                "openid" to (row["openid"] as? String ?: ""),
                "groupOpenid" to (row["group_openid"] as? String ?: ""),
                "direction" to (row["direction"] as? String ?: "in"),
                "content" to (row["content"] as? String ?: ""),
                "model" to (row["model"] as? String ?: ""),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0L)
            )
        }
    }

    /** 按渠道清空消息记录（channel 空=全部清空），返回清空条数 */
    fun clearPlatformMessages(channel: String = ""): Int {
        val count = if (channel.isBlank())
            (queryOne("SELECT COUNT(*) FROM platform_messages") as? Number)?.toInt() ?: 0
        else
            (queryOne("SELECT COUNT(*) FROM platform_messages WHERE channel=?", channel) as? Number)?.toInt() ?: 0
        if (channel.isBlank()) stmt("DELETE FROM platform_messages")
        else stmt("DELETE FROM platform_messages WHERE channel=?", channel)
        return count
    }
    fun setWeixinUserBound(openid: String, userId: Long) {
        val exists = queryOne("SELECT COUNT(*) FROM weixin_user_bindings WHERE wx_openid=?", openid) ?: 0
        if (exists == 0L) stmt("INSERT INTO weixin_user_bindings (wx_openid,bound_user_id,created_at) VALUES (?,?,?)", openid, userId, System.currentTimeMillis())
        else stmt("UPDATE weixin_user_bindings SET bound_user_id=? WHERE wx_openid=?", userId, openid)
        // ★ v1.166 记忆迁移：把该 openid 历史微信记忆（wx:{openid} 与 wx:{botId}:{openid}）迁进账号记忆，避免「单独用户记忆没同步」
        runCatching {
            val oldMems = query("SELECT content, type, emotion, importance, timestamp FROM brain_memory WHERE tags=? OR tags LIKE ?", "wx:$openid", "wx:%:$openid")
            if (oldMems.isNotEmpty()) {
                for (m in oldMems) {
                    val c = (m["content"] as? String)?.trim().orEmpty()
                    if (c.isNotBlank()) {
                        stmt("INSERT INTO brain_memory (user_id,title,content,type,emotion,importance,timestamp,source,tags,model_id) VALUES (?,?,?,?,?,?,?,'wx_migrated','', '')",
                            userId, "微信对话", c.take(500), (m["type"] as? String) ?: "short", (m["emotion"] as? String) ?: "neutral",
                            (m["importance"] as? Number)?.toInt() ?: 5, (m["timestamp"] as? Number)?.toLong() ?: System.currentTimeMillis())
                    }
                }
                stmt("DELETE FROM brain_memory WHERE tags=? OR tags LIKE ?", "wx:$openid", "wx:%:$openid")
            }
        }
    }

    /** 获取微信 openid 绑定的网关账号 User（未绑定返回 null） */
    fun getWeixinBoundUser(openid: String): com.qitong.gateway.model.User? {
        val boundId = (queryOne("SELECT bound_user_id FROM weixin_user_bindings WHERE wx_openid=?", openid) as? Number)?.toLong() ?: 0
        return if (boundId > 0) getUserById(boundId) else null
    }

    fun clearWeixinUserBound(openid: String) {
        stmt("UPDATE weixin_user_bindings SET bound_user_id=0 WHERE wx_openid=?", openid)
    }

    fun setWeixinUserPerm(openid: String, level: Int) {
        val exists = queryOne("SELECT COUNT(*) FROM weixin_user_bindings WHERE wx_openid=?", openid) ?: 0
        if (exists == 0L) stmt("INSERT INTO weixin_user_bindings (wx_openid,perm_level,created_at) VALUES (?,?,?)", openid, level.coerceIn(0, 4), System.currentTimeMillis())
        else stmt("UPDATE weixin_user_bindings SET perm_level=? WHERE wx_openid=?", level.coerceIn(0, 4), openid)
    }

    fun getWeixinUserPerm(openid: String): Int {
        return (queryOne("SELECT perm_level FROM weixin_user_bindings WHERE wx_openid=?", openid) as? Number)?.toInt() ?: 1
    }

    /** 微信运行日志（只保留最近 50 条，对齐 qq_logs） */
    fun addWeixinLog(botId: Long, wxOpenid: String, type: String, content: String, latencyMs: Long = 0) {
        stmt("INSERT INTO weixin_logs (bot_id,wx_openid,type,content,latency_ms,created_at) VALUES (?,?,?,?,?,?)",
            botId, wxOpenid, type, content.take(500), latencyMs, System.currentTimeMillis())
        runCatching {
            val cnt = (queryOne("SELECT COUNT(*) FROM weixin_logs") as? Number)?.toLong() ?: 0
            if (cnt > 50) stmt("DELETE FROM weixin_logs WHERE id NOT IN (SELECT id FROM weixin_logs ORDER BY id DESC LIMIT 50)")
        }
    }

    fun getWeixinLogs(limit: Int = 200): List<Map<String, Any?>> =
        query("SELECT * FROM weixin_logs ORDER BY id DESC LIMIT $limit").map { row ->
            mapOf(
                "id" to ((row["id"] as Number).toLong()),
                "botId" to ((row["bot_id"] as? Number)?.toLong() ?: 0L),
                "wxOpenid" to (row["wx_openid"] as? String ?: ""),
                "type" to (row["type"] as? String ?: ""),
                "content" to (row["content"] as? String ?: ""),
                "latencyMs" to ((row["latency_ms"] as? Number)?.toLong() ?: 0L),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0L)
            )
        }

    /** ★ v72 微信日志单条删除 */
    fun deleteWeixinLog(id: Long) { stmt("DELETE FROM weixin_logs WHERE id=?", id) }
    /** ★ v72 微信日志清空 */
    fun clearWeixinLogs() { stmt("DELETE FROM weixin_logs") }

    fun getQqUsers(limit: Int = 200): List<Map<String, Any?>> =
        query("SELECT * FROM qq_user_bindings ORDER BY last_active_at DESC LIMIT $limit").map { row ->
            mapOf(
                "openid" to (row["qq_openid"] as? String ?: ""),
                "displayName" to (row["display_name"] as? String ?: ""),
                "persona" to (row["persona"] as? String ?: ""),
                "aiEnabled" to ((row["ai_enabled"] as? Number)?.toInt() == 1),
                "totalMessages" to ((row["total_messages"] as? Number)?.toLong() ?: 0),
                "lastActiveAt" to ((row["last_active_at"] as? Number)?.toLong() ?: 0),
                "permLevel" to ((row["perm_level"] as? Number)?.toInt() ?: 1),
                "permFlags" to (row["perm_flags"] as? String ?: "")
            )
        }

    /** ★ v1.166 微信用户列表（对齐 getQqUsers，微信独立隔离：openid/botId 区分） */
    fun getWeixinUsers(limit: Int = 200): List<Map<String, Any?>> =
        query("SELECT * FROM weixin_user_bindings ORDER BY created_at DESC LIMIT $limit").map { row ->
            mapOf(
                "openid" to (row["wx_openid"] as? String ?: ""),
                "displayName" to (row["display_name"] as? String ?: ""),
                "boundUserId" to ((row["bound_user_id"] as? Number)?.toLong() ?: 0L),
                "permLevel" to ((row["perm_level"] as? Number)?.toInt() ?: 1),
                "permFlags" to (row["perm_flags"] as? String ?: ""),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0L)
            )
        }

    /** ★ v1.166 更新微信用户（备注/权限；对齐 QQ updateQqUser） */
    fun updateWeixinUser(openid: String, displayName: String?, permLevel: Int?, permFlags: String?) {
        displayName?.let { stmt("UPDATE weixin_user_bindings SET display_name=? WHERE wx_openid=?", it, openid) }
        permLevel?.let { stmt("UPDATE weixin_user_bindings SET perm_level=? WHERE wx_openid=?", it.coerceIn(0, 4), openid) }
        permFlags?.let { stmt("UPDATE weixin_user_bindings SET perm_flags=? WHERE wx_openid=?", it, openid) }
    }

    /** ★ v1.166 删除微信用户绑定记录（解绑） */
    fun deleteWeixinUser(openid: String) { stmt("DELETE FROM weixin_user_bindings WHERE wx_openid=?", openid) }

    /** ★ v1.166 删除微信用户记忆（含多 bot 隔离的 wx:{botId}:{openid} 全清） */
    fun clearWxUserAllMemories(openid: String) {
        stmt("DELETE FROM brain_memory WHERE tags=? OR tags=?", "wx:$openid", "wx:%:$openid")
        // 补一条兜底：LIKE 匹配 wx:{botId}:{openid}
        stmt("DELETE FROM brain_memory WHERE tags LIKE ?", "wx:%:$openid")
    }

    fun updateQqUser(openid: String, displayName: String?, persona: String?, aiEnabled: Boolean?) {
        touchQqUser(openid)
        displayName?.let { stmt("UPDATE qq_user_bindings SET display_name=? WHERE qq_openid=?", it, openid) }
        persona?.let { stmt("UPDATE qq_user_bindings SET persona=? WHERE qq_openid=?", it, openid) }
        aiEnabled?.let { stmt("UPDATE qq_user_bindings SET ai_enabled=? WHERE qq_openid=?", if (it) 1 else 0, openid) }
    }

    // ============ QQ 运行日志 ============

    fun addQqLog(botAppid: String, groupOpenid: String, userOpenid: String, type: String, content: String, latencyMs: Long = 0) {
        stmt("INSERT INTO qq_logs (bot_appid,group_openid,user_openid,type,content,latency_ms,created_at) VALUES (?,?,?,?,?,?,?)",
            botAppid, groupOpenid, userOpenid, type, content.take(500), latencyMs, System.currentTimeMillis())
        // 实时动态：只保留最近 50 条，超出自动删除旧记录
        trimQqLogs(50)
    }

    fun getQqLogs(limit: Int = 200, type: String? = null): List<Map<String, Any?>> {
        val rows = if (type.isNullOrBlank())
            query("SELECT * FROM qq_logs ORDER BY id DESC LIMIT $limit")
        else
            query("SELECT * FROM qq_logs WHERE type=? ORDER BY id DESC LIMIT $limit", type)
        return rows.map { row ->
            mapOf(
                "id" to ((row["id"] as Number).toLong()),
                "botAppid" to (row["bot_appid"] as? String ?: ""),
                "groupOpenid" to (row["group_openid"] as? String ?: ""),
                "userOpenid" to (row["user_openid"] as? String ?: ""),
                "type" to (row["type"] as? String ?: ""),
                "content" to (row["content"] as? String ?: ""),
                "latencyMs" to ((row["latency_ms"] as? Number)?.toLong() ?: 0),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0)
            )
        }
    }

    /** QQ 运行日志：保留最近 N 条，超出的自动删除（实时动态不无限堆积） */
    fun trimQqLogs(keep: Int = 50) {
        try { stmt("DELETE FROM qq_logs WHERE id NOT IN (SELECT id FROM qq_logs ORDER BY id DESC LIMIT ?)", keep) } catch (_: Exception) {}
    }

    /** QQ 运行日志：删除单条 */
    fun deleteQqLog(id: Long) { stmt("DELETE FROM qq_logs WHERE id=?", id) }

    /** QQ 运行日志：清空全部 */
    fun clearQqLogs() { stmt("DELETE FROM qq_logs") }

    // ============ 系统动态日志（首页⚡系统动态持久化，v1.166） ============

    /** 写入系统动态：模型切换/测速完成/故障转移/启动停止等重要事件 */
    fun addGatewayLog(type: String, content: String) {
        try {
            stmt("INSERT INTO gateway_logs (type,content,created_at) VALUES (?,?,?)",
                type, content.take(300), System.currentTimeMillis())
            // 只保留最近 30 条，避免无限堆积
            stmt("DELETE FROM gateway_logs WHERE id NOT IN (SELECT id FROM gateway_logs ORDER BY id DESC LIMIT 30)")
        } catch (_: Exception) {}
    }

    /** 读取最近系统动态（limit 默认 10 条，管理员可见全部，普通用户也可见全局动态但不含敏感信息） */
    fun getGatewayLogs(limit: Int = 10): List<Map<String, Any?>> {
        val rows = query("SELECT * FROM gateway_logs ORDER BY id DESC LIMIT $limit")
        return rows.map { row ->
            mapOf(
                "id" to ((row["id"] as Number).toLong()),
                "type" to (row["type"] as? String ?: "info"),
                "content" to (row["content"] as? String ?: ""),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0)
            )
        }
    }

    /** 清空系统动态（管理员） */
    fun clearGatewayLogs() { stmt("DELETE FROM gateway_logs") }

    // ============ 节点域名（v1.187：自定义接入域名，首页优先显示、支持多节点） ============

    /** 全部节点域名 */
    fun getNodeDomains(): List<Map<String, Any?>> =
        query("SELECT * FROM node_domains ORDER BY is_default DESC, id ASC").map { row ->
            mapOf(
                "id" to ((row["id"] as Number).toLong()),
                "domain" to (row["domain"] as? String ?: ""),
                "port" to ((row["port"] as? Number)?.toInt() ?: 80),
                "country" to (row["country"] as? String ?: ""),
                "note" to (row["note"] as? String ?: ""),
                "enabled" to ((row["enabled"] as? Number)?.toInt() == 1),
                "isDefault" to ((row["is_default"] as? Number)?.toInt() == 1),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0)
            )
        }

    /** 启用的节点域名（首页接入实例用；默认节点优先） */
    fun getEnabledNodeDomains(): List<Map<String, Any?>> =
        query("SELECT * FROM node_domains WHERE enabled=1 ORDER BY is_default DESC, id ASC").map { row ->
            mapOf(
                "id" to ((row["id"] as Number).toLong()),
                "domain" to (row["domain"] as? String ?: ""),
                "port" to ((row["port"] as? Number)?.toInt() ?: 80),
                "country" to (row["country"] as? String ?: ""),
                "note" to (row["note"] as? String ?: ""),
                "isDefault" to ((row["is_default"] as? Number)?.toInt() == 1)
            )
        }

    /** 添加节点域名（域名唯一；首条自动设默认） */
    fun addNodeDomain(domain: String, port: Int, country: String, note: String, enabled: Boolean): Long {
        val d = domain.trim().lowercase().removePrefix("https://").removePrefix("http://").trimEnd('/')
        if (d.isBlank()) return 0
        val exists = queryOne("SELECT id FROM node_domains WHERE domain=?", d)
        if (exists != null) return exists
        val first = queryOne("SELECT COUNT(*) FROM node_domains") ?: 0
        stmt(
            "INSERT INTO node_domains (domain,port,country,note,enabled,is_default,created_at) VALUES (?,?,?,?,?,?,?)",
            d, port, country, note, if (enabled) 1 else 0, if (first == 0L) 1 else 0, System.currentTimeMillis()
        )
        return queryOne("SELECT id FROM node_domains WHERE domain=?", d) ?: 0
    }

    /** 更新节点域名 */
    fun updateNodeDomain(id: Long, domain: String, port: Int, country: String, note: String, enabled: Boolean) {
        stmt(
            "UPDATE node_domains SET domain=?, port=?, country=?, note=?, enabled=? WHERE id=?",
            domain.trim().lowercase().removePrefix("https://").removePrefix("http://").trimEnd('/'),
            port, country, note, if (enabled) 1 else 0, id
        )
    }

    /** 删除节点域名 */
    fun deleteNodeDomain(id: Long) { stmt("DELETE FROM node_domains WHERE id=?", id) }

    /** 停用/启用节点域名 */
    fun setNodeDomainEnabled(id: Long, enabled: Boolean) {
        stmt("UPDATE node_domains SET enabled=? WHERE id=?", if (enabled) 1 else 0, id)
    }

    /** 设为默认节点 */
    fun setNodeDomainDefault(id: Long) {
        stmt("UPDATE node_domains SET is_default=0")
        stmt("UPDATE node_domains SET is_default=1 WHERE id=?", id)
    }

    /** 默认节点域名（无则返回空） */
    fun getDefaultNodeDomain(): Map<String, Any?>? =
        query("SELECT * FROM node_domains WHERE enabled=1 ORDER BY is_default DESC, id ASC LIMIT 1").firstOrNull()?.let { row ->
            mapOf(
                "id" to ((row["id"] as Number).toLong()),
                "domain" to (row["domain"] as? String ?: ""),
                "port" to ((row["port"] as? Number)?.toInt() ?: 80),
                "country" to (row["country"] as? String ?: ""),
                "note" to (row["note"] as? String ?: "")
            )
        }

    /** 按群清理聊天记录（群聊天记录单独管理） */
    fun clearQqLogsByGroup(groupOpenid: String) { stmt("DELETE FROM qq_logs WHERE group_openid=?", groupOpenid) }

    /** 概览统计：今日消息数 / 群数 / 用户数。 */
    fun qqOverview(): Map<String, Any?> {
        val dayStart = System.currentTimeMillis() / 86400000 * 86400000
        return mapOf(
            "todayMessages" to (queryOne("SELECT COUNT(*) FROM qq_logs WHERE created_at>=?", dayStart) ?: 0),
            "totalGroups" to (queryOne("SELECT COUNT(*) FROM qq_groups") ?: 0),
            "totalUsers" to (queryOne("SELECT COUNT(*) FROM qq_user_bindings") ?: 0),
            "totalCommands" to (queryOne("SELECT COUNT(*) FROM qq_commands WHERE enabled=1") ?: 0),
            "todayErrors" to (queryOne("SELECT COUNT(*) FROM qq_logs WHERE type='error' AND created_at>=?", dayStart) ?: 0)
        )
    }

    // ============ QQ 积分/签到 ============

    fun getQqPoints(openid: String, groupOpenid: String = ""): Map<String, Any?> {
        val row = query("SELECT * FROM qq_points WHERE openid=? AND group_openid=?", openid, groupOpenid).firstOrNull()
        if (row == null) return mapOf("openid" to openid, "groupOpenid" to groupOpenid, "points" to 0, "signCount" to 0, "lastSignDate" to "")
        return mapOf(
            "openid" to (row["openid"] as String),
            "groupOpenid" to (row["group_openid"] as? String ?: ""),
            "points" to ((row["points"] as? Number)?.toInt() ?: 0),
            "signCount" to ((row["sign_count"] as? Number)?.toInt() ?: 0),
            "lastSignDate" to (row["last_sign_date"] as? String ?: "")
        )
    }

    /** 按群查询积分排行（群隔离） */
    fun getAllQqPoints(groupOpenid: String = "", limit: Int = 200): List<Map<String, Any?>> =
        query("SELECT * FROM qq_points WHERE group_openid=? ORDER BY points DESC LIMIT $limit", groupOpenid).map { row ->
            mapOf(
                "openid" to (row["openid"] as String),
                "groupOpenid" to (row["group_openid"] as? String ?: ""),
                "points" to ((row["points"] as? Number)?.toInt() ?: 0),
                "signCount" to ((row["sign_count"] as? Number)?.toInt() ?: 0),
                "lastSignDate" to (row["last_sign_date"] as? String ?: "")
            )
        }

    /** 签到（按群独立）：今日已签返回 null；否则返回本次获得积分。 */
    fun signQqUser(openid: String, reward: Int, groupOpenid: String = ""): Int? {
        val today = java.time.LocalDate.now().toString()
        val cur = query("SELECT last_sign_date, points, sign_count FROM qq_points WHERE openid=? AND group_openid=?", openid, groupOpenid).firstOrNull()
        if (cur != null) {
            if ((cur["last_sign_date"] as? String) == today) return null
            stmt("UPDATE qq_points SET points=points+?, sign_count=sign_count+1, last_sign_date=?, updated_at=? WHERE openid=? AND group_openid=?",
                reward, today, System.currentTimeMillis(), openid, groupOpenid)
        } else {
            stmt("INSERT INTO qq_points (openid,group_openid,points,sign_count,last_sign_date,updated_at) VALUES (?,?,?,?,?,?)",
                openid, groupOpenid, reward, 1, today, System.currentTimeMillis())
        }
        return reward
    }

    /** 按群调整积分 */
    fun adjustQqPoints(openid: String, delta: Int, groupOpenid: String = "") {
        val exists = queryOne("SELECT COUNT(*) FROM qq_points WHERE openid=? AND group_openid=?", openid, groupOpenid) ?: 0
        if (exists == 0L) {
            stmt("INSERT INTO qq_points (openid,group_openid,points,updated_at) VALUES (?,?,?,?)", openid, groupOpenid, delta, System.currentTimeMillis())
        } else {
            stmt("UPDATE qq_points SET points=points+?, updated_at=? WHERE openid=? AND group_openid=?", delta, System.currentTimeMillis(), openid, groupOpenid)
        }
    }

    // ============ QQ 长期大脑记忆（复用 brain_memory 表，tags=qq:{openid}） ============
    /** 读取某 QQ 用户最近的记忆（用于注入 system 上下文）。★v1.168 tag 参数支持场景隔离，默认 qq:{openid} 兼容旧调用 */
    fun getQqBrainMemories(openid: String, limit: Int = 6, tag: String = "qq:$openid"): List<String> {
        val rows = query(
            "SELECT content FROM brain_memory WHERE tags=? ORDER BY timestamp DESC LIMIT $limit",
            tag
)
        return rows.map { (it["content"] as? String).orEmpty() }.filter { it.isNotBlank() }
    }
    /** ★ v1.230 QQ 关键词记忆检索：按当前提问关键词精准搜历史记忆（未绑定用户场景隔离 tag），供每次问答自动注入 */
    fun searchQqBrainMemories(openid: String, keyword: String, limit: Int = 3, tag: String = "qq:$openid"): List<String> {
        val kw = keyword.trim()
        if (kw.isBlank()) return emptyList()
        return try {
            val rows = query(
                "SELECT content FROM brain_memory WHERE tags=? AND content LIKE ? ORDER BY timestamp DESC LIMIT $limit",
                tag, "%$kw%"
            )
            rows.map { (it["content"] as? String).orEmpty() }.filter { it.isNotBlank() }
        } catch (e: Exception) { emptyList() }
    }
    /** ★ v1.230 微信关键词记忆检索：按当前提问关键词精准搜微信独立记忆（tags=wx:{botId}:{openid} 多 bot 隔离） */
    fun searchWxBrainMemories(openid: String, keyword: String, limit: Int = 3, botId: Long = 0L): List<String> {
        val kw = keyword.trim()
        if (kw.isBlank()) return emptyList()
        val tags = if (botId > 0) "wx:$botId:$openid" else "wx:$openid"
        return try {
            val rows = query(
                "SELECT content FROM brain_memory WHERE tags=? AND content LIKE ? ORDER BY timestamp DESC LIMIT $limit",
                tags, "%$kw%"
            )
            rows.map { (it["content"] as? String).orEmpty() }.filter { it.isNotBlank() }
        } catch (e: Exception) { emptyList() }
    }

    /** v47 读取某 QQ 用户高频记忆（access_count>=5，注入系统提示词强化记住） */
    fun getQqBrainPromoted(openid: String, minHits: Int = 5, limit: Int = 8): List<String> {
        val rows = query(
            "SELECT content FROM brain_memory WHERE tags=? AND access_count>=? ORDER BY access_count DESC, timestamp DESC LIMIT $limit",
            "qq:$openid", minHits
        )
        return rows.map { (it["content"] as? String).orEmpty() }.filter { it.isNotBlank() }
    }

    /** 写入一条 QQ 用户记忆。★v1.168 tag 参数支持场景隔离（群聊/私聊分开存，默认 qq:{openid} 兼容旧调用） */
    fun saveQqBrainMemory(openid: String, content: String, type: String = "short", tag: String = "qq:$openid") {
        stmt(
            "INSERT INTO brain_memory (user_id,title,content,type,emotion,importance,timestamp,access_count,source,tags,model_id) VALUES (0,?,?,?,?,?,?,0,'qq',?, '')",
            openid, content.take(500), type, "neutral", 5, System.currentTimeMillis(), tag
        )
    }
/** 清空某 QQ 用户记忆。 */
    fun clearQqBrainMemories(openid: String) {
        stmt("DELETE FROM brain_memory WHERE tags=?", "qq:$openid")
    }

    /** 读取某 QQ 用户记忆明细（带 id/时间，供前端单条删除）。 */
    fun getQqBrainMemoryItems(openid: String, limit: Int = 100): List<Map<String, Any?>> =
        query("SELECT id, content, type, timestamp FROM brain_memory WHERE tags=? ORDER BY timestamp DESC LIMIT $limit", "qq:$openid").map { row ->
            mapOf(
                "id" to ((row["id"] as? Number)?.toLong() ?: 0L),
                "content" to (row["content"] as? String).orEmpty(),
                "type" to (row["type"] as? String).orEmpty(),
                "timestamp" to ((row["timestamp"] as? Number)?.toLong() ?: 0L)
            )
        }
    /** 删除单条 QQ 用户记忆。 */
    fun deleteQqBrainMemoryById(id: Long) {
        stmt("DELETE FROM brain_memory WHERE id=? AND tags LIKE 'qq:%'", id)
    }

    // ============ ★ v1.115 群级公共记忆（复用 brain_memory 表，tags=group:{groupOpenid}，群内话题公共沉淀） ============

    /** 读取某群最近的公共记忆（注入 system，群内成员共享群话题上下文）。 */
    fun getGroupBrainMemories(groupOpenid: String, limit: Int = 5): List<String> {
        val rows = query(
            "SELECT content FROM brain_memory WHERE tags=? ORDER BY timestamp DESC LIMIT $limit",
            "group:$groupOpenid"
        )
        return rows.map { (it["content"] as? String).orEmpty() }.filter { it.isNotBlank() }
    }

    /** 写入一条群公共记忆。 */
    fun saveGroupBrainMemory(groupOpenid: String, content: String, type: String = "short") {
        stmt(
            "INSERT INTO brain_memory (user_id,title,content,type,emotion,importance,timestamp,access_count,source,tags,model_id) VALUES (0,?,?,?,?,?,?,0,'group',?, '')",
            groupOpenid, content.take(500), type, "neutral", 4, System.currentTimeMillis(), "group:$groupOpenid"
        )
    }

    /** 清空某群公共记忆。 */
    fun clearGroupBrainMemories(groupOpenid: String) {
        stmt("DELETE FROM brain_memory WHERE tags=?", "group:$groupOpenid")
    }

    /** 自动过期：清理 N 天前的群记忆。 */
    fun cleanOldGroupMemories(days: Int = 15) {
        val cutoff = System.currentTimeMillis() - days * 86400000L
        stmt("DELETE FROM brain_memory WHERE tags LIKE 'group:%' AND timestamp < ?", cutoff)
    }

    /** 读取某群记忆明细（供前端单条删除）。 */
    fun getGroupBrainMemoryItems(groupOpenid: String, limit: Int = 100): List<Map<String, Any?>> =
        query("SELECT id, content, type, timestamp FROM brain_memory WHERE tags=? ORDER BY timestamp DESC LIMIT $limit", "group:$groupOpenid").map { row ->
            mapOf(
                "id" to ((row["id"] as? Number)?.toLong() ?: 0L),
                "content" to (row["content"] as? String).orEmpty(),
                "type" to (row["type"] as? String).orEmpty(),
                "timestamp" to ((row["timestamp"] as? Number)?.toLong() ?: 0L)
            )
        }

    /** 删除单条群记忆。 */
    fun deleteGroupBrainMemoryById(id: Long) {
        stmt("DELETE FROM brain_memory WHERE id=? AND tags LIKE 'group:%'", id)
    }



    /** 自动过期：清理 N 天前的 QQ 记忆。 */
    fun cleanOldQqMemories(days: Int = 30) {
        val cutoff = System.currentTimeMillis() - days * 86400000L
        stmt("DELETE FROM brain_memory WHERE tags LIKE 'qq:%' AND timestamp < ?", cutoff)
    }

    // ============ ★ v1.115 微信长期大脑记忆（复用 brain_memory 表，tags=wx:{openid}，对齐 QQ） ============

    /** ★ v1.166 读取某微信用户最近的记忆（多 bot 隔离：botId>0 只读该 bot 的记忆；botId=0 读全部微信记忆） */
    fun getWxBrainMemories(openid: String, limit: Int = 6, botId: Long = 0L): List<String> {
        val tags = if (botId > 0) "wx:$botId:$openid" else "wx:$openid"
        val rows = query(
            "SELECT content FROM brain_memory WHERE tags=? ORDER BY timestamp DESC LIMIT $limit",
            tags
        )
        return rows.map { (it["content"] as? String).orEmpty() }.filter { it.isNotBlank() }
    }

    /** ★ v1.166 写入一条微信用户记忆（多 bot 隔离：botId>0 时 tags=wx:{botId}:{openid}，各微信 bot 记忆互不串） */
    fun saveWxBrainMemory(openid: String, content: String, type: String = "short", botId: Long = 0L) {
        val tags = if (botId > 0) "wx:$botId:$openid" else "wx:$openid"
        stmt(
            "INSERT INTO brain_memory (user_id,title,content,type,emotion,importance,timestamp,access_count,source,tags,model_id) VALUES (0,?,?,?,?,?,?,0,'weixin',?, '')",
            openid, content.take(500), type, "neutral", 5, System.currentTimeMillis(), tags
        )
    }

    /** ★ v1.166 清空某微信用户记忆（多 bot 隔离：botId>0 只清该 bot 的；botId=0 清全部微信记忆） */
    fun clearWxBrainMemories(openid: String, botId: Long = 0L) {
        if (botId > 0) stmt("DELETE FROM brain_memory WHERE tags=?", "wx:$botId:$openid")
        else stmt("DELETE FROM brain_memory WHERE tags=?", "wx:$openid")
    }

    /** ★ v1.166 读取某微信用户记忆明细（供前端单条删除；多 bot 隔离）。 */
    fun getWxBrainMemoryItems(openid: String, limit: Int = 100, botId: Long = 0L): List<Map<String, Any?>> {
        val tags = if (botId > 0) "wx:$botId:$openid" else "wx:$openid"
        return query("SELECT id, content, type, timestamp FROM brain_memory WHERE tags=? ORDER BY timestamp DESC LIMIT $limit", tags).map { row ->
            mapOf(
                "id" to ((row["id"] as? Number)?.toLong() ?: 0L),
                "content" to (row["content"] as? String).orEmpty(),
                "type" to (row["type"] as? String).orEmpty(),
                "timestamp" to ((row["timestamp"] as? Number)?.toLong() ?: 0L)
            )
        }
    }

    /** 删除单条微信用户记忆。 */
    fun deleteWxBrainMemoryById(id: Long) {
        stmt("DELETE FROM brain_memory WHERE id=? AND tags LIKE 'wx:%'", id)
    }

    /** 自动过期：清理 N 天前的微信记忆。 */
    fun cleanOldWxMemories(days: Int = 30) {
        val cutoff = System.currentTimeMillis() - days * 86400000L
        stmt("DELETE FROM brain_memory WHERE tags LIKE 'wx:%' AND timestamp < ?", cutoff)
    }

    // ==================== Agent V2（机器人 Agent 化）数据访问 ====================
    /*
     * 说明：stmt / query 是 private，跨包不可调（见 DEV_GUIDE 踩坑 47）。
     * 故在 Database 类内加 public 包装，AgentV2Store 只调这些包装方法。
     * 全部走 runCatching 兜底，任何一条失败都不影响网关主流程。
     */

    /** 建 Agent V2 所需的表（幂等，启动时执行一次） */
    fun initAgentV2Tables() {
        val ddls = listOf(
            """CREATE TABLE IF NOT EXISTS bot_events (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                trace_id TEXT NOT NULL,
                platform TEXT NOT NULL,
                session_key TEXT NOT NULL,
                role TEXT NOT NULL,
                content TEXT,
                ts INTEGER NOT NULL
            )""",
            "CREATE INDEX IF NOT EXISTS idx_bot_events_trace ON bot_events(trace_id)",
            "CREATE INDEX IF NOT EXISTS idx_bot_events_session ON bot_events(session_key, ts)",
            """CREATE TABLE IF NOT EXISTS agent_traces (
                trace_id TEXT PRIMARY KEY,
                session_key TEXT NOT NULL,
                user_id TEXT NOT NULL,
                status TEXT NOT NULL,
                steps INTEGER DEFAULT 0,
                total_tokens INTEGER DEFAULT 0,
                cost REAL DEFAULT 0,
                started_at INTEGER NOT NULL,
                ended_at INTEGER
            )""",
            """CREATE TABLE IF NOT EXISTS user_facts (
                user_id TEXT NOT NULL,
                key TEXT NOT NULL,
                value TEXT NOT NULL,
                confidence REAL DEFAULT 1.0,
                updated_at INTEGER NOT NULL,
                PRIMARY KEY (user_id, key)
            )""",
            """CREATE TABLE IF NOT EXISTS session_summaries (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                session_key TEXT NOT NULL,
                summary TEXT NOT NULL,
                token_before INTEGER NOT NULL,
                ts INTEGER NOT NULL
            )""",
            "CREATE INDEX IF NOT EXISTS idx_summaries_session ON session_summaries(session_key, ts)",
            """CREATE TABLE IF NOT EXISTS sandbox_jobs (
                job_id TEXT PRIMARY KEY,
                trace_id TEXT,
                lang TEXT NOT NULL,
                backend TEXT,
                image TEXT,
                cmd TEXT,
                stdout TEXT,
                stderr TEXT,
                exit_code INTEGER,
                duration_ms INTEGER,
                ts INTEGER NOT NULL
            )""",
            "CREATE INDEX IF NOT EXISTS idx_sandbox_trace ON sandbox_jobs(trace_id, ts)",
            """CREATE TABLE IF NOT EXISTS outbound_sessions (
                session_key TEXT PRIMARY KEY,
                platform TEXT NOT NULL,
                last_seen INTEGER NOT NULL,
                caps_json TEXT
            )""",
            """CREATE TABLE IF NOT EXISTS cron_jobs (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                session_key TEXT NOT NULL,
                text TEXT NOT NULL,
                run_at INTEGER NOT NULL,
                repeat_cron TEXT,
                created_by TEXT,
                fired INTEGER DEFAULT 0
            )""",
            "CREATE INDEX IF NOT EXISTS idx_cron_runat ON cron_jobs(run_at, fired)",
        )
        ddls.forEach { sql -> runCatching { stmt(sql) } }
        println("[AgentV2] 数据表就绪（bot_events/agent_traces/user_facts/session_summaries/sandbox_jobs/outbound_sessions/cron_jobs）")
    }

    /** 通用读（Agent V2 用） */
    fun v2Query(sql: String, vararg args: Any?): List<Map<String, Any?>> =
        runCatching { query(sql, *args) }.getOrElse { emptyList() }

    /** 通用写（Agent V2 用） */
    fun v2Exec(sql: String, vararg args: Any?): Boolean =
        runCatching { stmt(sql, *args); true }.getOrElse { false }

    /** 读单个数值（Agent V2 用） */
    fun v2QueryLong(sql: String, vararg args: Any?): Long =
        runCatching { queryOne(sql, *args) }.getOrNull() ?: 0L

    /** 批量写（单事务，避免每行 open/close） */
    fun v2Batch(sql: String, rows: List<List<Any?>>): Int {
        if (rows.isEmpty()) return 0
        return runCatching {
            var n = 0
            synchronized(this) {
                conn.autoCommit = false
                try {
                    conn.prepareStatement(sql).use { ps ->
                        rows.forEach { row ->
                            row.forEachIndexed { i, v -> ps.setObject(i + 1, v) }
                            ps.addBatch()
                        }
                        val r = ps.executeBatch()
                        n = r.size
                    }
                    conn.commit()
                } catch (e: Exception) {
                    runCatching { conn.rollback() }
                    throw e
                } finally {
                    runCatching { conn.autoCommit = true }
                }
            }
            n
        }.getOrElse { 0 }
    }
}
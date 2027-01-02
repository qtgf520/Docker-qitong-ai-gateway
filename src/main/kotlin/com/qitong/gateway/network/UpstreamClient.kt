package com.qitong.gateway.network

import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit

/**
 * 上游客户端 —— 支持 HTTP/HTTPS/SOCKS5 代理及账号密码认证
 * 对齐原APP UpstreamClient.kt（精简为纯JVM版）
 */
object UpstreamClient {

    @Volatile
    private var currentConfig: ProxyConfig? = null

    @Volatile
    private var client: OkHttpClient = createClient()

    data class ProxyConfig(
        val type: String = "HTTP",
        val host: String = "",
        val port: Int = 0,
        val username: String = "",
        val password: String = "",
        val enabled: Boolean = false
    ) {
        val isValid: Boolean get() = enabled && host.isNotBlank() && port > 0
    }

    private fun createClient(): OkHttpClient = createClientWith(currentConfig)

    /**
     * ★ v1.318.15 无副作用版客户端构建：显式传入代理配置，不再临时改写全局 currentConfig。
     * 旧写法在 build 时先把 currentConfig 换成 cfg 再还原，高并发下其它线程会读到别人的代理配置。
     */
    private fun createClientWith(config: ProxyConfig?): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)   // ★ v1.166 连接超时 60→8s：provider 网络不通立即切下一个，杜绝"发出去卡60秒"
            .readTimeout(60, TimeUnit.SECONDS)    // ★ v1.166 读超时 120→60s：流式长思考兜底；非流式走 clientShort 20s 快速失败
            .writeTimeout(60, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .callTimeout(0, TimeUnit.SECONDS)
            // ★ v1.107 万人并发转发：连接池 5→200、每host并发 5→200、Dispatcher 256 线程（顶得住高并发）
            .connectionPool(ConnectionPool(200, 60, TimeUnit.SECONDS))
            .dispatcher(okhttp3.Dispatcher(java.util.concurrent.Executors.newFixedThreadPool(256)).apply {
                maxRequests = 512
                maxRequestsPerHost = 200
            })

        if (config != null && config.isValid) {
            when (config.type.uppercase()) {
                "HTTP", "HTTPS" -> {
                    val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress(config.host, config.port))
                    builder.proxy(proxy)
                    if (config.username.isNotBlank()) {
                        builder.proxyAuthenticator { _, response ->
                            if (response.code == 407) {
                                val credential = okhttp3.Credentials.basic(config.username, config.password)
                                response.request.newBuilder()
                                    .header("Proxy-Authorization", credential)
                                    .build()
                            } else {
                                null
                            }
                        }
                    }
                    if (config.type.uppercase() == "HTTPS") {
                        // ★ v1.318.22 安全收紧：原实现无条件 trust-all（任何证书都通过 + 关闭主机名校验），
                        //   等于把走 HTTPS 代理的流量暴露给中间人。改为默认走系统信任库，
                        //   只有显式配置了 gateway_config proxy_trust_all_certs=true 才放行（兼容自签代理）。
                        runCatching {
                            if (configReader?.invoke("proxy_trust_all_certs", "false")?.toBoolean() == true) {
                                val trustAllCerts = arrayOf<javax.net.ssl.X509TrustManager>(object : javax.net.ssl.X509TrustManager {
                                    override fun checkClientTrusted(chain: Array<java.security.cert.X509Certificate>?, authType: String?) {}
                                    override fun checkServerTrusted(chain: Array<java.security.cert.X509Certificate>?, authType: String?) {}
                                    override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = arrayOf()
                                })
                                val sslContext = javax.net.ssl.SSLContext.getInstance("TLS")
                                sslContext.init(null, trustAllCerts, java.security.SecureRandom())
                                builder.sslSocketFactory(sslContext.socketFactory, trustAllCerts[0])
                                builder.hostnameVerifier { _, _ -> true }
                                println("[UpstreamClient] HTTPS 代理启用了 proxy_trust_all_certs（自签证书放行）")
                            }
                        }
                    }
                }
                "SOCKS5", "SOCKS" -> {
                    val socketFactory = Socks5SocketFactory(
                        proxyHost = config.host,
                        proxyPort = config.port,
                        username = config.username,
                        password = config.password
                    )
                    builder.socketFactory(socketFactory)
                }
            }
        }
        return builder.build()
    }

    fun setProxy(config: ProxyConfig?) {
        currentConfig = config
        client = createClient()
    }

    fun getCurrentProxy(): ProxyConfig? = currentConfig

    // ============ ★ v1.318.15 按代理档案构建客户端（绑定服务商多选走代理） ============
    //   背景：老版只有 setProxy 一个全局开关，全库 0 处调用 → 代理能力空转。
    //   现在按「代理档案」构建独立 OkHttpClient 并按 key 缓存；调用方用 getClientForProxy()。
    private val profileClients = java.util.concurrent.ConcurrentHashMap<String, OkHttpClient>()

    /** 由代理参数构建 key（不含密码明文，用 hashCode 参与区分） */
    private fun profileKey(cfg: ProxyConfig): String =
        "${cfg.type.uppercase()}|${cfg.host}|${cfg.port}|${cfg.username}|${cfg.password.hashCode()}"

    /** 按代理配置取客户端（命中缓存复用；无效配置返回直连客户端） */
    fun getClientForProxy(cfg: ProxyConfig?, stream: Boolean = true): OkHttpClient {
        if (cfg == null || !cfg.isValid) return getClient(false, stream)
        val key = profileKey(cfg)
        val base = profileClients.getOrPut(key) {
            createClientWith(cfg)
        }
        if (stream) return base
        // 非流式：派生一个读写超时较短的子客户端（只改超时，代理设置原样继承）
        return runCatching {
            base.newBuilder().readTimeout(20, TimeUnit.SECONDS).callTimeout(40, TimeUnit.SECONDS).build()
        }.getOrDefault(base)
    }

    /** 清空代理客户端缓存（代理配置变更时调用） */
    fun clearProxyCache() { profileClients.clear() }

    /**
     * ★ v1.318.15 代理解析钩子：启动时由 Main 注入（读 proxy_profiles 找该服务商绑定的代理）。
     * 放在这里是为了让「测速 / 大脑 / 预热 / 主转发」四条出站路径共用同一套判定，
     * 不至于只有主转发走代理、其它路径直连（那样用户会以为代理没生效）。
     */
    @Volatile
    private var proxyResolver: ((Long) -> ProxyConfig?)? = null

    /** ★ v1.318.22 配置读取钩子（Main 启动时注入）：用于读 gateway_config，如 proxy_trust_all_certs */
    @Volatile
    private var configReader: ((String, String) -> String)? = null

    fun setConfigReader(reader: (String, String) -> String) { configReader = reader }

    fun setProxyResolver(resolver: (Long) -> ProxyConfig?) { proxyResolver = resolver }

    /**
     * 统一入口：按服务商 id 命中绑定代理就用代理客户端，没命中按模型 useProxy 旧开关回落。
     * @param providerId 服务商 id（<=0 时直接按 useProxy 回落）
     */
    fun getClientForProvider(providerId: Long, useProxy: Boolean, stream: Boolean = true): OkHttpClient {
        val cfg = runCatching { if (providerId > 0) proxyResolver?.invoke(providerId) else null }.getOrNull()
        return if (cfg != null && cfg.isValid) getClientForProxy(cfg, stream)
        else getClient(useProxy, stream)
    }

    /** 该服务商是否真的绑定了可用代理（用于 UI/日志区分「走代理」与「回落直连」） */
    fun hasProxyForProvider(providerId: Long): Boolean {
        val cfg = runCatching { if (providerId > 0) proxyResolver?.invoke(providerId) else null }.getOrNull()
        return cfg != null && cfg.isValid
    }

    private var directClient: OkHttpClient = createDirectClient()

    private fun createDirectClient(): OkHttpClient {
        return OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)   // ★ v1.166 连接超时 60→8s
            .readTimeout(60, TimeUnit.SECONDS)    // ★ v1.166 读超时 120→60s
            .writeTimeout(60, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .callTimeout(0, TimeUnit.SECONDS)
            // ★ v1.107 万人并发转发：连接池 5→200、每host并发 5→200、Dispatcher 256 线程
            .connectionPool(ConnectionPool(200, 60, TimeUnit.SECONDS))
            .dispatcher(okhttp3.Dispatcher(java.util.concurrent.Executors.newFixedThreadPool(256)).apply {
                maxRequests = 512
                maxRequestsPerHost = 200
            })
            .build()
    }

    /** 根据模型是否走代理返回客户端 */
    fun getClient(useProxy: Boolean): OkHttpClient =
        if (useProxy) client else directClient

    /** ★ v1.109 非流式请求客户端（readTimeout 60s 兜底，防上游挂起卡死「调佣不回复」）；流式用上面无限超时的 client */
    @Volatile
    private var clientShort: OkHttpClient? = null
    @Volatile
    private var directShort: OkHttpClient? = null

    fun getClient(useProxy: Boolean, stream: Boolean): OkHttpClient {
        if (stream) return getClient(useProxy)
        if (useProxy) {
            if (clientShort == null) clientShort = createClient().newBuilder().readTimeout(20, TimeUnit.SECONDS).callTimeout(40, TimeUnit.SECONDS).build()
            return clientShort!!
        }
        if (directShort == null) directShort = createDirectClient().newBuilder().readTimeout(20, TimeUnit.SECONDS).callTimeout(40, TimeUnit.SECONDS).build()
        return directShort!!
    }

    /** 获取默认客户端 */
    fun getOkHttpClient(): OkHttpClient = client
}
# 綦桐AI网关 · nginx 反向代理配置模板（v1.318.24 起）

> 按源码实际行为对齐编写，改完必须 `nginx -t` 通过再 `nginx -s reload`。
> 改前务必 `cp` 一份 `.bak-v版本-时间戳` 备份。

## 为什么需要这些参数（对齐源码）

| 源码事实 | nginx 必须做的事 |
|---|---|
| 网关流式转发走 SSE (`Content-Type: text/event-stream`)，逐片 `flush()` | `proxy_buffering off`、`gzip off`、`proxy_cache off`，否则 nginx 攒批 → 客户端感觉「不动」 |
| 上游非流式总超时 ≥120s、流式读空闲 ≥180s、15s 一次心跳 | `proxy_read_timeout` 必须 ≥ 600s，`send_timeout` 同样放宽 |
| 后台终端日志 SSE 已在响应头写 `X-Accel-Buffering: no` | 仍建议单开 `/api/terminal` location 显式关缓冲 |
| 多模态请求（图片/视频 base64）体积大 | `client_max_body_size` 调到 100~200m |
| 客户端 IP 用于登录防爆破 / 限流（源码 `remoteIp()` 读 `X-Forwarded-For` 首段） | 必须 `proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;` 与 `X-Real-IP` |
| 页面无服务端鉴权，token 存 localStorage | 不要用 nginx 做鉴权分流；不要 `location.href` 式跳转分流 |
| 网关端口：Web 后台 18080、OpenAI 兼容 18889 | `/ → 18080`、`/v1 → 18889/v1` |

## 网关站点模板（参考线上 ai.jili5.cn）

```nginx
# http 上下文顶部
upstream qitong_gw_v1  { server 127.0.0.1:18889; keepalive 64; }
upstream qitong_gw_web { server 127.0.0.1:18080; keepalive 16; }

server {
    listen 80;
    listen 443 ssl http2;
    server_name ai.jili5.cn;

    ssl_certificate     /www/server/panel/vhost/cert/ai.jili5.cn/fullchain.pem;
    ssl_certificate_key /www/server/panel/vhost/cert/ai.jili5.cn/privkey.pem;
    add_header Strict-Transport-Security "max-age=31536000";

    # ===== OpenAI 兼容入口：SSE 真流式 =====
    location ^~ /v1 {
        proxy_pass http://qitong_gw_v1;
        proxy_set_header Host $http_host;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;
        proxy_set_header X-Forwarded-Host $host;
        proxy_http_version 1.1;
        proxy_set_header Connection "";

        proxy_buffering off;
        proxy_request_buffering off;
        proxy_cache off;
        gzip off;
        chunked_transfer_encoding on;

        proxy_connect_timeout 10s;
        proxy_send_timeout 600s;
        proxy_read_timeout 600s;
        send_timeout 600s;
        client_max_body_size 200m;
    }

    # ===== 后台终端日志 SSE =====
    location ^~ /api/terminal {
        proxy_pass http://qitong_gw_web;
        proxy_set_header Host $http_host;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;
        proxy_http_version 1.1;
        proxy_set_header Connection "";
        proxy_buffering off;
        proxy_request_buffering off;
        proxy_cache off;
        gzip off;
        proxy_connect_timeout 10s;
        proxy_send_timeout 600s;
        proxy_read_timeout 600s;
        send_timeout 600s;
    }

    # ===== Web 后台 =====
    location ^~ / {
        proxy_pass http://qitong_gw_web;
        proxy_set_header Host $http_host;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;
        proxy_set_header X-Forwarded-Host $host;
        proxy_http_version 1.1;
        proxy_set_header Connection "";
        proxy_cache off;
        gzip on;
        gzip_types text/plain text/css application/json application/javascript text/xml application/xml image/svg+xml;
        proxy_connect_timeout 10s;
        proxy_send_timeout 600s;
        proxy_read_timeout 600s;
        send_timeout 600s;
        client_max_body_size 100m;
    }
}
```

> 注意：宝塔面板的 `proxy.conf` 里全局有 `proxy_cache cache_one;`（`/www/server/nginx/conf/proxy.conf`），
> 反代 API 的 location 必须显式 `proxy_cache off;`，否则 API 响应可能被缓存成「数据不更新」。

## 其他反代站补齐清单（v1.318.24 已改）

对 `dsh / qitong / tool.quanxin365.cn` 等补上：

```nginx
proxy_http_version 1.1;
proxy_set_header Upgrade $http_upgrade;
proxy_set_header Connection $connection_upgrade;
proxy_set_header X-Forwarded-Proto $scheme;
proxy_set_header X-Forwarded-Host $host;
proxy_set_header X-Forwarded-Port $server_port;
proxy_connect_timeout 10s;
proxy_send_timeout 600s;
proxy_read_timeout 600s;
send_timeout 600s;
proxy_buffering off;
proxy_cache off;
```

`$connection_upgrade` 来自宝塔已有的 `map`（`/www/server/panel/vhost/nginx/0.websocket.conf`），勿重复定义。

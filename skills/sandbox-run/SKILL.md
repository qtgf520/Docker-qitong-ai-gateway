---
name: sandbox-run
desc: 在隔离沙盒里跑 python/bash/node 代码做计算、解析、验证
trigger: 算一下|跑个脚本|执行代码|计算|统计一下|写个脚本|验证一下|解析
perm: member
risk: medium
allowed_tools: sandbox.exec, sandbox.capability
---
# 沙盒代码执行

需要真算一遍而不是靠脑补时用这个（大数运算、日期推算、JSON 解析、正则验证、批量字符串处理）。

## 先问自己：沙盒当前是什么后端
不确定就调 `sandbox.capability` 看一眼：
- `docker` = 强隔离
- `proot` = 受限隔离（当前线上是这种）
- `none` = 不可用，**这种情况下不要硬调 exec**，直接告诉用户沙盒不可用

## 执行
调 `sandbox.exec`，参数：
- `lang`：`python` / `bash` / `node`
- `code`：源码

环境约束（必须提前考虑，否则跑出来一堆报错）：
- **无网络**，不要写 `requests` / `curl` 这类联网代码
- 资源受限、有超时，别写死循环和长时间轮询
- 跑完即销毁，**文件不会保留**，别指望下一次还能读到上次写的文件

## 输出纪律
把 stdout 的关键结果提炼给用户，不要整段贴原始输出。
退出码非 0 时，读 stderr 找到真正原因再解释，不要只说「执行失败」。
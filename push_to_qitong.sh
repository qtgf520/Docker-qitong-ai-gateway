#!/bin/bash
# 推送到本地自建 Gitea（qitong-app-1，内网开发协作仓库）
# ⚠️ 本仓库为内网协作，可含敏感信息；线上 GitHub/GitCode 严禁泄露
cd /data/user/0/com.ai.assistance.operit/files/workspace/docker-qitong-111
export GIT_SSH_COMMAND="ssh -p 30222 -i /root/.ssh/qitong_app1_deploy -o StrictHostKeyChecking=accept-new"
git push qitong master 2>&1

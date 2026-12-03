#!/bin/bash
# 推送到自建 Gitea（qitong-app-1）
cd /data/user/0/com.ai.assistance.operit/files/workspace/docker-qitong-111
export GIT_SSH_COMMAND="ssh -i /root/.ssh/qitong_app1_deploy -o StrictHostKeyChecking=accept-new"
git push qitong master 2>&1

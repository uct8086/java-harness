# syntax=docker/dockerfile:1

# ============ 构建阶段：Node + pnpm 构建静态资源 ============
FROM node:22-alpine AS build
WORKDIR /build

# 国内网络默认走 npmmirror；可通过 --build-arg NPM_REGISTRY=... / PNPM_VERSION=... 覆盖
ARG NPM_REGISTRY=https://registry.npmmirror.com
ARG PNPM_VERSION=12.29.0
ENV npm_config_registry=${NPM_REGISTRY}

RUN npm install -g pnpm@${PNPM_VERSION} --no-audit --no-fund

# 先复制依赖清单安装依赖，利用 Docker 层缓存
COPY package.json pnpm-lock.yaml pnpm-workspace.yaml ./
RUN pnpm install --frozen-lockfile

COPY . .
RUN pnpm build

# ============ 运行阶段：Nginx 托管静态资源并反代 /api ============
FROM nginx:1.27-alpine

# nginx.conf: SPA fallback + /api 反向代理（含 SSE /api/chat/stream 透传）
COPY nginx.conf /etc/nginx/conf.d/default.conf
COPY --from=build /build/dist /usr/share/nginx/html

EXPOSE 80

HEALTHCHECK --interval=15s --timeout=5s --start-period=10s --retries=5 \
    CMD wget -q -O /dev/null http://127.0.0.1/ || exit 1

FROM node:24-alpine AS frontend
WORKDIR /frontend
COPY frontend/package.json frontend/package-lock.json ./
RUN npm ci
COPY frontend/vite.config.js ./
COPY frontend/src/ ./src/
COPY frontend/static/ ./static/
RUN npm run build

FROM python:3.12-slim
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1
WORKDIR /app
COPY requirements.txt ./
RUN pip install --no-cache-dir -r requirements.txt
COPY app.py sessions.py terminal.py workloads.py webapp.py webhooks.py hook_inbox.py hook_profiles.py slack_profile.py vm.py install-desktop.sh ./
COPY --from=frontend /frontend/build/ frontend/build/
USER 10001:10001
EXPOSE 8080
CMD ["uvicorn", "app:create_app", "--factory", "--host", "0.0.0.0", "--port", "8080", "--workers", "1", "--ws-max-size", "16777216", "--ws-max-queue", "4", "--no-access-log"]

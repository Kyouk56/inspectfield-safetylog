# SafetyLog auth worker (Cloudflare Worker) - local dev in Docker.
# Usage:
#   docker build -t safetylog-server .
#   docker run --rm -p 8787:8787 -v ${PWD}:/app -v /app/node_modules safetylog-server
# Note: copy wrangler.example.toml to wrangler.toml and set local secrets/bindings as needed.
FROM node:20-bookworm-slim
WORKDIR /app
COPY package*.json ./
RUN npm ci
COPY . .
EXPOSE 8787
CMD ["npx", "wrangler", "dev", "--ip", "0.0.0.0", "--port", "8787"]

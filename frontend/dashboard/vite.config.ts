/// <reference types="vitest/config" />
import react from "@vitejs/plugin-react";
import tailwindcss from "@tailwindcss/vite";
import { defineConfig } from "vite";

// dev proxy to api-bff: same-origin requests, no CORS, ws upgrade included
export default defineConfig({
  plugins: [react(), tailwindcss()],
  test: {
    // pact's native mock server cannot share a process with other test files
    pool: "forks",
    poolOptions: { forks: { singleFork: true } },
    fileParallelism: false,
  },
  server: {
    port: 5173,
    proxy: {
      "/api": {
        target: "http://localhost:8084",
        ws: true,
        // the bff is cookieless (jwt auth); drop other local apps' cookies
        configure: (proxy) =>
          proxy.on("proxyReq", (proxyReq) => proxyReq.removeHeader("cookie")),
      },
    },
  },
});

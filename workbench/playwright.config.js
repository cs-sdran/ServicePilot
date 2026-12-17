import { defineConfig } from '@playwright/test'

export default defineConfig({
  testDir: './e2e',
  timeout: 120000,
  workers: 1,
  expect: { timeout: 25000 },
  use: {
    baseURL: process.env.SERVICEPILOT_UI_BASE_URL || 'http://127.0.0.1:8088',
    screenshot: 'only-on-failure',
    launchOptions: process.env.PLAYWRIGHT_CHROMIUM_EXECUTABLE
      ? { executablePath: process.env.PLAYWRIGHT_CHROMIUM_EXECUTABLE } : {},
  },
})

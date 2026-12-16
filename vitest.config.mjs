// The Worker and its Durable Object, tested inside workerd: `npm run
// check` builds the bundle wrangler.jsonc names and runs test/worker/.
import { defineConfig } from 'vitest/config';
import { cloudflareTest } from '@cloudflare/vitest-plugin';

export default defineConfig({
  plugins: [
    cloudflareTest({
      wrangler: { configPath: './wrangler.jsonc' },
      // no test reaches a Cloudflare account: the AI binding stays local
      remoteBindings: false,
      miniflare: {
        bindings: {
          // the agent's key for the tests, valid for the next hour
          AGENT_KEY: `${Date.now() + 3600000}.test-agent-key-0123456789`,
          MODERATION: 'off',
          TURNSTILE_SECRET: '',
          // a key made for the tests only
          VAPID_PRIVATE_KEY: '{"kty":"EC","crv":"P-256","x":"ZE_GT7PFYTDqkyr5A7id2D6rLKMhi6LRVzItGBdLwNg","y":"sI_VZ7iORVjydAgBvR1v6pfGaauhDtuTsWrnjWmG9P4","d":"gIOb6C-jI222-NhzNIVwc2Roe9hvnaXy9C-DS4EtYAM"}',
        },
      },
    }),
  ],
  test: {
    include: ['test/worker/**/*.test.mjs'],
    testTimeout: 30000,
    onUnhandledError(error) {
      if (error.durableObjectId) return false;
    },
  },
});

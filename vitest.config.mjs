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
          ADMIN_TOKEN: 'test-admin-token',
          MODERATION: 'off',
          TURNSTILE_SECRET: '',
          MAIL_FROM: 'hello@site.test',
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

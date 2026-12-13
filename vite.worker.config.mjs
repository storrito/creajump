import cljf from 'clojurific/vite';

// The site as a Cloudflare Worker: `vite build --config
// vite.worker.config.mjs` writes dist/worker/creajump.js with the
// Worker's default export and the Durable Object class `Site`, which
// wrangler.jsonc names. The pages are the client build (vite.config.mjs)
// into dist/public, the Worker's assets.
export default {
  publicDir: false,
  plugins: [
    cljf({
      outputDir: 'target/worker',
      compilerOptions: {
        'js-entries': {
          creajump: {
            exports: {
              default: "'creajump.worker/handler",
              Site: "'creajump.worker.site/Site",
            },
          },
        },
      },
      manifest: false,
    }),
  ],
  build: {
    ssr: true,
    outDir: 'dist/worker',
    rolldownOptions: {
      input: {},
      external: [/^node:/, /^cloudflare:/],
      output: { entryFileNames: '[name].js', codeSplitting: false },
    },
  },
  ssr: {
    target: 'webworker',
    noExternal: true,
  },
};

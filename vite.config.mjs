import cljf from 'clojurific/vite';

// The pages: the feed (index.html, creajump.client) and the creator's
// admin (admin.html, creajump.admin), built into dist/public with
// public/ (legal texts, icons). dist/public is the Worker's assets.
// `npx vite` serves them with hot reloading; API requests go to
// `wrangler dev` on :8787.

const worker = 'http://localhost:8787';

const page = (command) => (command === 'build'
  ? { outputDir: 'target/client', compilerOptions: '{:replicant/asserts? false}' }
  : { outputDir: 'target/client-dev' });

export default ({ command }) => ({
  plugins: [cljf(page(command))],
  build: {
    outDir: 'dist/public',
    emptyOutDir: true,
    rolldownOptions: {
      input: { index: 'index.html', admin: 'admin.html' },
    },
  },
  server: {
    proxy: {
      '/api': worker,
      '/admin/api': worker,
      '/media': worker,
      '/.well-known': worker,
    },
  },
});

import { sveltekit } from '@sveltejs/kit/vite';
import { defineConfig } from 'vite';

export default defineConfig({
  plugins: [sveltekit()],
  server: {
    // `npm run dev` proxies API calls to a locally running backend.
    proxy: { '/api': process.env.DISCOUNTEER_API ?? 'http://localhost:8080' }
  }
});

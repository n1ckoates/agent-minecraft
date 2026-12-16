# agent-minecraft website

This directory is a standalone Next.js app. Run these commands inside `web/` with Node.js 24 and npm.

```sh
npm ci
npm run dev
```

Open [localhost:3000](http://localhost:3000). To test the production build, run `npm run build` followed by `npm start`.

On Vercel, set the project's **Root Directory** to `web` and keep the Next.js defaults. The homepage is prerendered during the build.

Format and lint from the repository root with `./gradlew format` and `./gradlew jsLint`. See [CONTRIBUTING.md](../CONTRIBUTING.md#formatting-and-linting).

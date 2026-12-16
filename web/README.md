# agent-minecraft website

This directory is a standalone Next.js app. Run these commands inside `web/` with Node.js 24 and npm.

```sh
npm ci
npm run dev
```

Open [localhost:3000](http://localhost:3000). To test the production build, run `npm run build` followed by `npm start`.

On Vercel, set the project's **Root Directory** to `web` and keep the Next.js defaults. The homepage is prerendered during the build.

## Cottage illustration

The site serves the checked-in [SVG](public/cottage.svg). After editing [the block layout or drawing code](scripts/blueprint.mjs), run `node scripts/blueprint.mjs` and commit the regenerated SVG.

To preview the same blocks with an installed copy of agent-minecraft, run the following from `web/`.

```sh
mkdir -p build
node scripts/blueprint.mjs --tsv > build/cottage.tsv
agent-minecraft preview world build/cottage.tsv build/cottage.png 36 24.33 44.5 143.13 22.62 --fov 19 --time day --size 800x720
```

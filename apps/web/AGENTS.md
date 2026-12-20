# Ritoma site

Read [the frontend guide](../../docs/frontend/README.md).

- Keep React Router framework modules and document composition in `src/app`.
  Delegate product screens to `pages` through their public APIs.
- Prerender only public content. Keep browser globals out of module and render
  paths evaluated at build time. Keep user data out of HTML and route payloads.
- Check the built HTML, hydration, metadata and direct navigation for changed
  routes. Verify mobile, laptop and desktop layout against the supplied design.
- Keep the query cache local to the application. Do not import admin code.

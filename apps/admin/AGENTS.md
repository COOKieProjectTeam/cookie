# Ritoma admin

Read [the frontend guide](../../docs/frontend/README.md).

- Keep SPA routing and providers in `src/app`. The admin owns its session,
  navigation, cache and forms. Do not import the site.
- Check deep links, missing permissions, retries, double submission and
  unsaved changes for affected workflows. Authorization belongs on the server.
- Never embed operator credentials or call an internal service from the SPA.
  Obtain a browser-facing contract before implementing an integration.
- Keep domain rules in their owning service. Keep reusable presentation in
  the UI kit and admin-specific compositions in this application.

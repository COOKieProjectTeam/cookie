// @vitest-environment-options {"url":"https://admin.localhost/"}
import { afterEach, expect, test, vi } from "vitest";
import { startAdmin } from "./browser";

afterEach(() => {
  vi.unstubAllGlobals();
});

test.each(["locks", "channel"])(
  "handles blocked %s before mounting without contacting the BFF",
  (blocked) => {
    const request = vi.fn();
    vi.stubGlobal("fetch", request);
    vi.stubGlobal("navigator", {
      get locks() {
        if (blocked === "locks")
          throw new DOMException("blocked", "SecurityError");
        return { request: vi.fn() };
      },
    });
    vi.stubGlobal(
      "BroadcastChannel",
      class {
        constructor() {
          throw new DOMException("blocked", "SecurityError");
        }
      },
    );
    expect(location.protocol).toBe("https:");
    const browser = startAdmin();
    try {
      expect(browser.session.getState().phase).toBe("unsupported");
      expect(request).not.toHaveBeenCalled();
    } finally {
      browser.close();
    }
  },
);

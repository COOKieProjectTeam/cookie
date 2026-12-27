import { AxeBuilder } from "@axe-core/playwright";
import { expect, test } from "@playwright/test";

for (const [title, port] of [
  ["Ritoma", 4173],
  ["Ritoma Admin", 4174],
] as const) {
  test(title, async ({ page }) => {
    const errors: string[] = [];
    page.on("pageerror", (error) => errors.push(error.message));
    page.on("requestfailed", (request) => errors.push(request.url()));
    page.on("console", (message) => {
      if (message.type() === "error") errors.push(message.text());
    });
    page.on("response", (response) => {
      if (response.status() >= 400) errors.push(response.url());
    });
    const response = await page.goto(`http://127.0.0.1:${port}/`);
    expect(response?.ok()).toBe(true);
    if (port === 4173) expect(await response?.text()).toContain("<main");
    await expect(page).toHaveTitle(title);
    await expect(page.getByRole("main")).toHaveCount(1);
    if (port === 4173) {
      await expect(
        page.getByRole("heading", { name: "Вход в Ritoma" }),
      ).toBeVisible();
      await expect(page.locator("meta[name=referrer]")).toHaveAttribute(
        "content",
        "no-referrer",
      );
      expect(
        await page.evaluate(
          () => document.documentElement.scrollWidth <= window.innerWidth,
        ),
      ).toBe(true);
    }
    const { violations } = await new AxeBuilder({ page })
      .withTags(["wcag2a", "wcag2aa", "wcag21a", "wcag21aa", "wcag22aa"])
      .analyze();
    expect(violations).toEqual([]);
    expect(errors).toEqual([]);
  });
}

test("Storybook renders the UI kit guide", async ({ page }) => {
  await page.goto(
    "http://127.0.0.1:4175/iframe.html?id=ritoma-о-библиотеке--docs&viewMode=docs",
  );
  await expect(page.getByRole("heading", { name: "Ritoma UI" })).toBeVisible();
});

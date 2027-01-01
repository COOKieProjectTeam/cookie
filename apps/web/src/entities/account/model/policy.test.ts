import { expect, test } from "vitest";
import { emailIssue, passwordIssue } from "./policy";

test("domain policy applies only to new addresses and accepts IDNs", () => {
  for (const host of [
    "example.ru",
    "почта.РФ",
    "example.XN--P1AI",
    "пример。рф",
  ]) {
    expect(emailIssue("user@" + host, true)).toBeUndefined();
  }
  expect(emailIssue("user@example.ru.net", true)?.field).toBe("email");
  expect(emailIssue("user@example.ru.net", false)).toBeUndefined();
  expect(emailIssue("user@@example.ru", false)?.field).toBe("email");
});

test("new passwords use NFC code points, retain spaces, reject controls and broken Unicode", () => {
  expect(passwordIssue("a".repeat(13) + "e\u0301")).toBeDefined();
  expect(passwordIssue("a".repeat(13) + "e\u0301 ")).toBeUndefined();
  expect(passwordIssue("🍊".repeat(14))).toBeDefined();
  expect(passwordIssue("🍊".repeat(128))).toBeUndefined();
  expect(passwordIssue("🍊".repeat(129))).toBeDefined();
  for (const char of ["\u0000", "\u0085", "\u2028", "\u2029", "\ud800"]) {
    expect(passwordIssue("a".repeat(15) + char)).toBeDefined();
  }
});

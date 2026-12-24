import { expect, test } from "vitest";
import { parseLink } from "./verification";

const id = "c5df0a02-65f7-4141-b965-7dfd8cd9e140";
const valid = "#action=signup&challengeId=" + id + "&code=000123";
test("verification links preserve leading zeros and ignore unrelated fields", () => {
  expect(parseLink(valid + "&redirect=https://example.com")).toEqual({
    action: "signup",
    challengeId: id,
    code: "000123",
  });
  expect(parseLink(valid.replace("signup", "reset"))).toEqual({
    action: "reset",
    challengeId: id,
    code: "000123",
  });
  expect(parseLink("#other")).toBeUndefined();
  expect(parseLink("#token=legacy")).toBe("legacy");
});
test("ambiguous or malformed fragments cannot become account commands", () => {
  for (const link of [
    valid + "&action=reset",
    valid + "&challengeId=" + id,
    valid + "&code=987654",
    valid.slice(0, -1),
    valid + "45",
    valid.replace("000123", "٠٠٠١٢٣"),
    valid.replace("signup", "change"),
    valid.replace(id, "invalid"),
    valid.replace("signup", "login"),
  ])
    expect(parseLink(link)).toBe("invalid");
});

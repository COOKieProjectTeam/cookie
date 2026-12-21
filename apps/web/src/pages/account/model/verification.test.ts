import { expect, test } from "vitest";
import { parseLink } from "./verification";

const id = "c5df0a02-65f7-4141-b965-7dfd8cd9e140";
const valid = "#action=signup&challengeId=" + id + "&code=00012345";
test("verification links preserve leading zeros and ignore unrelated fields", () => {
  expect(parseLink(valid + "&redirect=https://example.com")).toEqual({
    action: "signup",
    challengeId: id,
    code: "00012345",
  });
  expect(parseLink("#other")).toBeUndefined();
  expect(parseLink("#token=legacy")).toBe("legacy");
});
test("ambiguous or malformed fragments cannot become account commands", () => {
  for (const link of [
    valid + "&action=reset",
    valid + "&challengeId=" + id,
    valid + "&code=98765432",
    valid.slice(0, -1),
    valid.replace(id, "invalid"),
    valid.replace("signup", "login"),
  ])
    expect(parseLink(link)).toBe("invalid");
});

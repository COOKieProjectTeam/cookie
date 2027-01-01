import { expect, test } from "vitest";
import { consumeVerificationLink, parseVerificationLink } from "./verification";

const id = "741522d3-be36-4af4-8121-8a7dbdcff8fd";
const fragment = `#action=reset&challengeId=${id}&code=012345`;

test.each(["signup", "reset"])("parses exactly one %s challenge", (action) => {
  expect(parseVerificationLink(fragment.replace("reset", action))).toEqual({
    action,
    challengeId: id,
    code: "012345",
  });
});

test.each([
  "",
  "#",
  fragment + "&action=reset",
  fragment + "&challengeId=" + id,
  fragment + "&%63ode=012345",
  fragment.replace("reset", "change"),
  fragment.replace(id, "invalid"),
  fragment.replace("012345", "０１２３４５"),
  fragment + "&extra=1",
  fragment.slice(0, -1),
  fragment + "%0A",
  fragment.replace("code=", "key="),
])("rejects malformed or ambiguous fragment %#", (hash) => {
  expect(parseVerificationLink(hash)).toBeNull();
});

test("clears malformed links, preserves router state and ignores the query", () => {
  for (const url of ["?" + fragment.slice(1), fragment + "&code=012345"]) {
    history.replaceState({ idx: 2, key: "abc" }, "", "/verify-email" + url);
    expect(consumeVerificationLink(window)).toBeNull();
    expect(history.state).toEqual({ idx: 2, key: "abc" });
    expect(location.href).toBe(location.origin + "/verify-email");
    expect(consumeVerificationLink(window)).toBeUndefined();
  }
});

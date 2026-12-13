import { useQueryClient } from "@tanstack/react-query";
import { renderHook } from "@testing-library/react";
import { expect, test } from "vitest";
import { QueryCacheProvider } from "./query-cache";

test("the cache lives for one application mount", () => {
  const mount = () =>
    renderHook(() => useQueryClient(), { wrapper: QueryCacheProvider });
  const first = mount();
  const client = first.result.current;
  first.rerender();
  expect(first.result.current).toBe(client);
  first.unmount();
  const second = mount();
  expect(second.result.current).not.toBe(client);
  second.unmount();
});

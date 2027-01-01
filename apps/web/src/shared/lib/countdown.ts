import { useEffect, useState } from "react";

export function useSecondsLeft(until: number) {
  const [, tick] = useState(0);
  const remaining = Math.max(0, until - Date.now());
  useEffect(() => {
    if (!remaining) return;
    const id = setTimeout(() => tick((n) => n + 1), Math.min(remaining, 1000));
    return () => clearTimeout(id);
  }, [remaining]);
  return Math.ceil(remaining / 1000);
}

import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { useState, type PropsWithChildren } from "react";

export function QueryCacheProvider({
  children,
  cache,
}: PropsWithChildren<{ cache?: QueryClient | undefined }>) {
  const [client] = useState(() => cache ?? new QueryClient());
  return <QueryClientProvider client={client}>{children}</QueryClientProvider>;
}

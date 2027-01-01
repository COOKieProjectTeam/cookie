import { useQuery } from "@tanstack/react-query";
import { useState } from "react";
import {
  failureOf,
  type Failure,
  type SessionClient,
  type Snapshot,
} from "@/shared/api";
import { useSession } from "./context";
import type { Session } from "./store";

export function useSessionQuery<T>(
  { client, snapshot, store }: Session,
  key: string,
  read: (client: SessionClient, snapshot: Snapshot) => Promise<T>,
  visibility: "private" | "public" = "private",
) {
  const { status, generation, formKey } = useSession();
  const isPublic = visibility === "public";
  // A refused read also invalidates the session. Do not fetch it in a loop
  // if the subsequent session check still returns the same proof.
  const [denied, setDenied] = useState<Failure | null>(null);
  const query = useQuery<T, Failure>({
    queryKey: [visibility, isPublic ? formKey : generation, key],
    staleTime: Infinity,
    enabled: status === "ready" && !denied,
    retry: false,
    gcTime: 0,
    networkMode: "always",
    refetchOnWindowFocus: false,
    refetchOnReconnect: false,
    queryFn: async () => {
      try {
        return await read(client, snapshot);
      } catch (reason) {
        const error = failureOf(reason);
        if (
          [401, 403, 409].includes(error.status) &&
          store.getState().snapshot === snapshot
        ) {
          setDenied(error);
          if (store.getState().generation === generation) store.invalidate();
        }
        throw error;
      }
    },
  });
  const error = denied ?? query.error;
  return {
    data: (isPublic || status === "ready") && !error ? query.data : undefined,
    error,
    retry() {
      setDenied(null);
      store.invalidate();
    },
  };
}

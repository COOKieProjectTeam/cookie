import { createContext, useContext, useSyncExternalStore } from "react";
import { initialState, type SessionStore } from "./store";

export const SessionContext = createContext<SessionStore | null>(null);
const serverState = () => initialState;
const noopSubscribe = () => () => {};

export function useSession() {
  const store = useContext(SessionContext);
  const state = useSyncExternalStore(
    store?.subscribe ?? noopSubscribe,
    store?.getState ?? serverState,
    serverState,
  );
  return { store, ...state };
}

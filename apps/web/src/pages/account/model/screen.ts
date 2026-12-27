import type { Challenge, Action } from "./verification";
import type { DeletionReceipt, HealthAssessmentInput } from "@/shared/api";

export type Screen =
  | {
      name: "home";
      notice?: string;
      email?: string | undefined;
      signingOut?: boolean;
    }
  | {
      name:
        "help" | "sessions" | "two-factor" | "profile" | "delete" | "password";
    }
  | { name: "status"; owner: string; receipt?: DeletionReceipt }
  | { name: "send"; action: Action; email?: string | undefined }
  | { name: "verify"; challenge: Challenge };

export type Draft = { owner: string; input: HealthAssessmentInput };
export type Navigation = {
  draft: Draft | undefined;
  remember: (draft: Draft | undefined) => void;
  go: (screen: Screen) => void;
  verifyAfter: (
    action: Action,
    request: () => Promise<Challenge>,
  ) => Promise<void>;
  invalidateEmailChange: (scope: string) => void;
  switchSession: (scope: string | undefined, screen: Screen) => Promise<void>;
  receiptOwners: string[];
  pending: Challenge | undefined;
};

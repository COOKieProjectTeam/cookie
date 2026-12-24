import type { Challenge, Action } from "./verification";
import type { EmailChanges } from "./pending-mail";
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
  | { name: "status"; receipt?: DeletionReceipt }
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
  invalidateEmailChange: (before: EmailChanges) => void;
  switchSession: (scope: string | undefined, screen: Screen) => Promise<void>;
  receipt: boolean;
  pending: Challenge | undefined;
};

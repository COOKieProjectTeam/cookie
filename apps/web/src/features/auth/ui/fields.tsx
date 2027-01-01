import { useLayoutEffect, useRef, type ComponentProps } from "react";
import type { Factor, Issue } from "../model/validate";

type FieldProps = ComponentProps<"input"> & {
  label: string;
  hint?: string | undefined;
  issue: Issue | undefined;
};

export function Field({ label, hint, issue, ...input }: FieldProps) {
  const error = issue?.field === input.name ? issue?.message : undefined;
  const id = input.name + "-description";
  return (
    <div>
      <label htmlFor={input.name}>{label}</label>
      <input
        required
        id={input.name}
        {...input}
        aria-invalid={Boolean(error)}
        aria-describedby={hint || error ? id : undefined}
      />
      <div id={id}>
        {hint && <p className="hint">{hint}</p>}
        {error && (
          <p role="alert" tabIndex={-1}>
            {error}
          </p>
        )}
      </div>
    </div>
  );
}

export function EmailField({
  issue,
  hint,
}: Pick<FieldProps, "issue" | "hint">) {
  // Native type=email validation rejects Unicode domains in some browsers.
  return (
    <Field
      name="email"
      label="Электронная почта"
      type="text"
      inputMode="email"
      autoCapitalize="none"
      spellCheck={false}
      autoComplete="email"
      issue={issue}
      hint={hint}
    />
  );
}

export function FactorField({
  mode,
  change,
  issue,
  focusOnMount = true,
}: {
  mode: Factor;
  change: (mode: Factor) => void;
  issue: Issue | undefined;
  focusOnMount?: boolean;
}) {
  const recovery = mode === "recovery";
  const field = useRef<HTMLInputElement>(null);
  const previous = useRef(mode);
  useLayoutEffect(() => {
    if (focusOnMount || previous.current !== mode) field.current?.focus();
    previous.current = mode;
  }, [mode, focusOnMount]);
  return (
    <>
      <Field
        key={mode}
        ref={field}
        name="secondFactor"
        type="text"
        inputMode={recovery ? "text" : "numeric"}
        label={recovery ? "Резервный код" : "Код из приложения"}
        hint={
          recovery
            ? "32 символа. Каждый код можно использовать один раз."
            : "Введите 6 цифр из приложения для аутентификации."
        }
        autoComplete="one-time-code"
        autoCapitalize="none"
        spellCheck={false}
        issue={issue}
      />
      <button
        className="link"
        type="button"
        onClick={() => change(recovery ? "totp" : "recovery")}
      >
        {recovery
          ? "Использовать код из приложения"
          : "Использовать резервный код"}
      </button>
    </>
  );
}

export function Alert({ issue }: { issue: Issue | undefined }) {
  return issue && !issue.field ? (
    <p tabIndex={-1} role="alert">
      {issue.message}
    </p>
  ) : null;
}

export function Submit({
  label,
  remaining,
}: {
  label: string;
  remaining: number;
}) {
  return (
    <button type="submit" disabled={remaining > 0}>
      {label}
      {remaining ? ` через ${remaining} с` : ""}
    </button>
  );
}

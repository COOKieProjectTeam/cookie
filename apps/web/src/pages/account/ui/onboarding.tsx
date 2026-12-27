import { useQuery, useQueryClient } from "@tanstack/react-query";
import { useState, useEffect } from "react";
import {
  ApiFailure,
  signed,
  type HealthAssessmentInput,
  type HealthAssessmentPreview,
  type HealthNutritionTarget,
  type Profile,
} from "@/shared/api";
import { Form, Loading, value, useSeconds } from "./controls";
import type { Navigation } from "../model/screen";

type Preview = {
  input: HealthAssessmentInput;
  result: HealthAssessmentPreview;
  key: string;
};

const restrictions = {
  VEGAN: "Веганство",
  VEGETARIAN: "Вегетарианство",
  PESCATARIAN: "Пескетарианство",
  GLUTEN_FREE: "Без глютена",
  LACTOSE_FREE: "Без лактозы",
};
const allergens = {
  GLUTEN: "Глютен",
  CRUSTACEANS: "Ракообразные",
  EGGS: "Яйца",
  FISH: "Рыба",
  PEANUTS: "Арахис",
  SOY: "Соя",
  MILK: "Молоко",
  TREE_NUTS: "Орехи",
  CELERY: "Сельдерей",
  MUSTARD: "Горчица",
  SESAME: "Кунжут",
  SULPHITES: "Сульфиты",
  LUPIN: "Люпин",
  MOLLUSCS: "Моллюски",
};

function selected<T extends string>(
  data: FormData,
  name: string,
  options: Record<T, string>,
) {
  return new Set(
    (Object.keys(options) as T[]).filter((key) =>
      data.getAll(name).includes(key),
    ),
  );
}

function assessment(data: FormData, profile: Profile): HealthAssessmentInput {
  const weeklyChangeKg = Number(value(data, "weeklyChangeKg"));
  const currentWeightKg = Number(value(data, "currentWeightKg"));
  const targetWeightKg = Number(value(data, "targetWeightKg"));
  if (
    weeklyChangeKg &&
    Math.sign(targetWeightKg - currentWeightKg) !== Math.sign(weeklyChangeKg)
  )
    throw new ApiFailure(400, "TARGET_WEIGHT");
  const measuredAt = new Date();
  return {
    purpose: "INITIAL",
    profileVersion: profile.version,
    goalRevision: 0,
    timezone: profile.timezone,
    sex: value(data, "sex") as HealthAssessmentInput["sex"],
    birthDate: new Date(value(data, "birthDate")),
    heightCm: Number(value(data, "heightCm")),
    currentWeightKg,
    weeklyChangeKg,
    ...(weeklyChangeKg ? { targetWeightKg } : {}),
    activity: value(data, "activity") as HealthAssessmentInput["activity"],
    macroProfile: value(
      data,
      "macroProfile",
    ) as HealthAssessmentInput["macroProfile"],
    standardAdultPolicyApplies: value(data, "policy") === "yes",
    measuredAt,
    measurementOffsetMinutes: -measuredAt.getTimezoneOffset(),
    foodRestrictions: selected(data, "restrictions", restrictions),
    dietStyles: data.has("mediterranean")
      ? new Set(["MEDITERRANEAN"])
      : new Set(),
    allergies: selected(data, "allergens", allergens),
  };
}

function Target({
  label,
  target,
  unit = "г",
}: {
  label: string;
  target: HealthNutritionTarget | undefined;
  unit?: string;
}) {
  if (!target) return null;
  const amount =
    target.kind === "RANGE"
      ? target.low + "–" + target.high
      : target.kind === "UPPER_LIMIT"
        ? "до " + target.high
        : target.kind === "AT_LEAST"
          ? "от " + target.low
          : target.center;
  return (
    <li>
      {label} {amount} {unit}
    </li>
  );
}

function Questionnaire({
  profile,
  scope,
  nav,
  done,
}: {
  profile: Profile;
  scope: string;
  nav: Navigation;
  done: (id: string) => void;
}) {
  const [preview, setPreview] = useState<Preview>();
  const [stale, setStale] = useState(false);
  const cache = useQueryClient();
  const resume =
    nav.draft?.owner === profile.userId ? nav.draft.input : undefined;
  // Only interrupted form values survive reauthentication, in this page mount.
  // Never retain an assessment receipt, credential, or server-generated result.
  function interrupted(input: HealthAssessmentInput, error: unknown): never {
    if (error instanceof ApiFailure && error.code === "EXPIRED_SESSION")
      nav.remember({ input, owner: profile.userId });
    throw error;
  }
  const [change, setChange] = useState(Boolean(resume?.weeklyChangeKg));
  const result = preview?.result;
  const seconds = useSeconds(result?.expiresAt?.getTime());
  return (
    <>
      <h2>Питание и вес</h2>
      <div hidden={!!preview}>
        <Form
          label="Показать расчёт"
          submit={async (data) => {
            let input = assessment(data, profile);
            if (stale) {
              // Activation may have advanced the account's profile version.
              // Keep the draft mounted even if this read fails temporarily.
              const latest = await signed(
                scope,
                (api) => api.profile.getProfile(),
                true,
              ).catch((error) => interrupted(input, error));
              cache.setQueryData(["profile", scope], latest);
              if (latest.onboardingCompleted) return;
              input = assessment(data, latest);
            }
            const result = await signed(scope, (api) =>
              api.health.calculateNutritionAssessment({
                healthAssessmentInput: input,
              }),
            ).catch((error) => interrupted(input, error));
            setStale(false);
            setPreview({ input, result, key: crypto.randomUUID() });
          }}
        >
          <p>
            Проверьте часовой пояс в профиле. Укажите текущий вес, чтобы датой
            первого измерения стало сегодняшнее число.
          </p>
          <label>
            Пол для расчёта
            <select
              name="sex"
              defaultValue={resume?.sex ?? profile.sex ?? ""}
              required
            >
              <option value="" disabled>
                Выберите
              </option>
              <option value="FEMALE">Женский</option>
              <option value="MALE">Мужской</option>
            </select>
          </label>
          <label>
            Дата рождения
            <input
              type="date"
              name="birthDate"
              defaultValue={(resume?.birthDate ?? profile.birthDate)
                ?.toISOString()
                .slice(0, 10)}
              required
            />
          </label>
          <label>
            Рост, см
            <input
              type="number"
              step="0.01"
              min="30"
              max="300"
              name="heightCm"
              defaultValue={resume?.heightCm ?? profile.heightCm ?? ""}
              required
            />
          </label>
          <label>
            Вес сейчас, кг
            <input
              type="number"
              step="0.01"
              min="0.01"
              max="999.99"
              name="currentWeightKg"
              defaultValue={resume?.currentWeightKg}
              required
            />
          </label>
          <label>
            Физическая активность
            <select
              name="activity"
              required
              defaultValue={resume?.activity ?? profile.activityLevel ?? ""}
            >
              <option value="" disabled>
                Выберите
              </option>
              <option value="INACTIVE">Минимальная</option>
              <option value="LOW_ACTIVE">Низкая</option>
              <option value="ACTIVE">Высокая</option>
              <option value="VERY_ACTIVE">Очень высокая</option>
            </select>
          </label>
          <label>
            Изменение веса за неделю
            <select
              name="weeklyChangeKg"
              defaultValue={resume?.weeklyChangeKg ?? "0"}
              onChange={(event) => setChange(event.target.value !== "0")}
            >
              <option value="0">Сохранить вес</option>
              <option value="-0.25">Снизить на 0,25 кг</option>
              <option value="0.25">Увеличить на 0,25 кг</option>
            </select>
          </label>
          {change && (
            <label>
              Целевой вес, кг
              <input
                type="number"
                step="0.01"
                min="0.01"
                max="999.99"
                name="targetWeightKg"
                defaultValue={resume?.targetWeightKg}
                required
              />
            </label>
          )}
          <label>
            Питание
            <select
              name="macroProfile"
              defaultValue={
                resume?.macroProfile ??
                (["KETO", "LOW_CARB", "HIGH_PROTEIN"] as const).find((item) =>
                  profile.dietPreferences.has(item),
                ) ??
                "BALANCED"
              }
            >
              <option value="BALANCED">Сбалансированное</option>
              <option value="HIGH_PROTEIN">Больше белка</option>
              <option value="LOW_CARB">Меньше углеводов</option>
              <option value="KETO">Кето</option>
            </select>
          </label>
          <details>
            <summary>Предпочтения и ограничения</summary>
            {Object.entries(restrictions).map(([key, label]) => (
              <label key={key} className="check">
                <input
                  type="checkbox"
                  name="restrictions"
                  value={key}
                  defaultChecked={(
                    resume?.foodRestrictions ?? profile.dietPreferences
                  ).has(key as keyof typeof restrictions)}
                />
                {label}
              </label>
            ))}
            <label className="check">
              <input
                type="checkbox"
                name="mediterranean"
                defaultChecked={(
                  resume?.dietStyles ?? profile.dietPreferences
                ).has("MEDITERRANEAN")}
              />
              Средиземноморский рацион
            </label>
          </details>
          <details>
            <summary>Аллергены</summary>
            {Object.entries(allergens).map(([key, label]) => (
              <label key={key} className="check">
                <input
                  type="checkbox"
                  name="allergens"
                  value={key}
                  defaultChecked={(resume?.allergies ?? profile.allergies).has(
                    key as keyof typeof allergens,
                  )}
                />
                {label}
              </label>
            ))}
          </details>
          <label>
            Подходит ли вам стандартный расчёт для взрослых от 19 лет?
            <select
              name="policy"
              defaultValue={
                resume ? (resume.standardAdultPolicyApplies ? "yes" : "no") : ""
              }
              required
            >
              <option value="" disabled>
                Выберите
              </option>
              <option value="yes">Да</option>
              <option value="no">Нет или не уверен(а)</option>
            </select>
          </label>
        </Form>
      </div>
      {preview && result && (
        <>
          <p>Предварительный расчёт по анкете</p>
          {result.outcome === "MAINTENANCE_PREVIEW_AVAILABLE" ? (
            <p>
              Для выбранной цели расчёт недоступен. Выберите сохранение веса и
              запросите новый расчёт.
            </p>
          ) : result.outcome === "NO_CALORIE_GOAL" ? (
            <p>Можно сохранить профиль без цели по калориям.</p>
          ) : (
            <ul>
              <Target label="Энергия" target={result.calories} unit="ккал" />
              <Target label="Белки" target={result.proteinG} />
              <Target label="Жиры" target={result.fatG} />
              <Target label="Углеводы" target={result.carbsG} />
              <Target label="Клетчатка" target={result.fiberG} />
            </ul>
          )}
          {result.receipt &&
            (seconds > 0 ? (
              <Form
                label="Сохранить анкету и вес"
                disabled={stale}
                submit={async () => {
                  const receipt = result.receipt;
                  if (!receipt) return;
                  const attempt = await signed(scope, (api) =>
                    api.profile.completeOnboarding({
                      idempotencyKey: preview.key,
                      goalAcceptance: { receipt, input: preview.input },
                    }),
                  ).catch((error) => {
                    if (
                      error instanceof ApiFailure &&
                      error.status === 409 &&
                      error.code === "NEEDS_NEW_PREVIEW"
                    )
                      setStale(true);
                    return interrupted(preview.input, error);
                  });
                  nav.remember(undefined);
                  done(attempt.onboardingId);
                }}
              >
                <p>
                  Сохраним параметры профиля и первое измерение веса.
                  Подтвердите расчёт в течение {Math.ceil(seconds / 60)} мин.
                </p>
              </Form>
            ) : (
              <p role="alert">Срок расчёта истёк. Запросите новый.</p>
            ))}
          <button
            className="link"
            type="button"
            onClick={() => setPreview(undefined)}
          >
            Вернуться к анкете
          </button>
        </>
      )}
    </>
  );
}

function Attempt({
  scope,
  onboardingId,
  restart,
}: {
  scope: string;
  onboardingId: string;
  restart: () => void;
}) {
  const cache = useQueryClient();
  const attempt = useQuery({
    queryKey: ["attempt", scope, onboardingId],
    queryFn: ({ signal }) =>
      signed(
        scope,
        (api) => api.profile.getGoalAttempt({ onboardingId }, { signal }),
        true,
      ),
    retry: false,
    refetchInterval: (query) =>
      query.state.data?.status === "PENDING" ? 10000 : false,
  });
  const status = attempt.data?.status;
  useEffect(() => {
    if (status === "COMPLETED" || status === "NEEDS_NEW_PREVIEW") {
      void cache.invalidateQueries({ queryKey: ["profile", scope] });
      void cache.invalidateQueries({ queryKey: ["assessment", scope] });
    }
  }, [cache, scope, status]);
  if (attempt.isError || !status)
    return <Loading error={attempt.error} retry={() => attempt.refetch()} />;
  if (status === "NEEDS_NEW_PREVIEW")
    return (
      <>
        <p>Расчёт нужно обновить.</p>
        <button className="link" type="button" onClick={restart}>
          Проверить анкету
        </button>
      </>
    );
  if (status === "COMPLETED") return <CurrentGoals scope={scope} />;
  return (
    <p role="status">
      Анкета принята. Расчёт продолжается. Статус обновится автоматически.
    </p>
  );
}

export function Onboarding({
  scope,
  profile,
  nav,
}: {
  scope: string;
  profile: Profile;
  nav: Navigation;
}) {
  const [attemptId, track] = useState<string>();
  const [started, begin] = useState(nav.draft?.owner === profile.userId);
  const current = useQuery({
    queryKey: ["assessment", scope],
    retry: false,
    enabled: !attemptId,
    queryFn: async ({ signal }) => {
      try {
        return await signed(
          scope,
          (api) => api.profile.getCurrentGoalAttempt({ signal }),
          true,
        );
      } catch (error) {
        if (
          error instanceof ApiFailure &&
          error.status === 404 &&
          error.code === "ATTEMPT_NOT_FOUND"
        )
          return null;
        throw error;
      }
    },
    refetchOnWindowFocus: false,
  });
  const id = attemptId ?? current.data?.onboardingId;
  if (id)
    return (
      <Attempt
        scope={scope}
        onboardingId={id}
        restart={() => {
          track(undefined);
          begin(true);
        }}
      />
    );
  if (current.isError || current.isPending)
    return <Loading error={current.error} retry={() => current.refetch()} />;
  if (profile.onboardingCompleted) return <CurrentGoals scope={scope} />;
  if (!started)
    return (
      <button type="button" className="outline" onClick={() => begin(true)}>
        Заполнить анкету питания
      </button>
    );
  return (
    <Questionnaire scope={scope} profile={profile} nav={nav} done={track} />
  );
}

function CurrentGoals({ scope }: { scope: string }) {
  const goal = useQuery({
    queryKey: ["goal", scope],
    retry: false,
    queryFn: async ({ signal }) => {
      try {
        return await signed(
          scope,
          (api) => api.profile.getCurrentGoal({ signal }),
          true,
        );
      } catch (error) {
        if (
          error instanceof ApiFailure &&
          error.status === 404 &&
          error.code === "GOAL_NOT_FOUND"
        )
          return null;
        throw error;
      }
    },
  });
  if (goal.isError || goal.isPending)
    return <Loading error={goal.error} retry={() => goal.refetch()} />;
  return (
    <>
      <p>Профиль заполнен.</p>
      {goal.data?.calories ? (
        <ul>
          <Target label="Энергия" unit="ккал" target={goal.data.calories} />
        </ul>
      ) : (
        <small>Активной цели по калориям нет.</small>
      )}
    </>
  );
}

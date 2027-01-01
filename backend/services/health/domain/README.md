# Nutrition policy

Preview and acceptance call the same policy with the effective local day, trusted profile
and current observation. A valid measurement does not authorize a personalized program.
A policy exclusion produces no numeric prescription. Only explicit consent can turn this
outcome into a goal. A measurement correction or removal cannot authorize a different
program. Recheck the surviving observations in measurement order.

The policy uses the [Health Canada EER tables](https://www.canada.ca/en/health-canada/services/food-nutrition/healthy-eating/dietary-reference-intakes/tables/equations-estimate-energy-requirement.html)
for ages 14–18 and 19+ independently from the age gates for entry (14), self-direction
(18) and [adult BMI](https://www.cdc.gov/bmi/adult-calculator/bmi-categories.html) (20).
[CDC BMI-for-age](https://www.cdc.gov/bmi/child-teen-calculator/bmi-categories.html)
uses sex and completed month until age 20. The resource uses P5, P85 and P95 for rows 168.5
through 239.5 from the [CDC data file](https://www.cdc.gov/growthcharts/data/zscore/bmiagerev.csv)
(SHA-256 cbeea0e8d500ee15c652f3fdc45bcd02cb9c15d4d1e86f4d8048bbfea8d166e5).
Each [half-month row](https://www.cdc.gov/growthcharts/cdc-data-files.htm) covers the entire month.

## Scope of the first release

- A current BMI below P5 or in the CDC severe obesity category (at least 120% of P95
  or at least 35) needs individual assessment before applying these equations to a
  young person. For adults aged 20+, the technical limits from the
  [WHO STEPS survey, p. 3-5-3](https://www.who.int/docs/default-source/ncds/ncd-surveillance/steps/steps-manual.pdf#page=185)
  bound automatic support. The choice to withhold an automatic recommendation is
  product policy. Recorded measurements remain available for correction or confirmation.
- BMI uses unrounded mass and height. Current or target underweight precludes a
  prescription. Elevated target BMI precludes automated gain. It does not prevent
  a reduction from a higher starting weight. Age-specific screening at 18–19
  checks current anthropometry only. No future weight is inferred from current
  height. Self-directed change is available as a personal reference at 18–19.
- Automatic plans use the balanced 20/30/50 split. For adults aged 20+ the retained
  product settings are ±0.25 kg/week, ±275 kcal/day and a ±100 kcal generated
  range. The lower edge must be at least 1500 kcal/day. These settings carry no
  promise of a particular rate of change. A maintenance suggestion requires a
  fresh preview with no target mass and zero rate.
- A manual reference is always `personalOnly`. There is no validated general rule
  authorizing automatic menus, rewards or deficit reminders from arbitrary personal
  calorie differences and macro proportions. The reference can be compared with
  diary entries. A point has no implicit range. Calories are whole points or bounded
  intervals. Macros also support one-sided limits. The shared input step is taken
  as 0.1 g when any submitted gram value has a fractional part, otherwise 1 g.
  The resulting 1.35 or 9 kcal rounding allowance applies only to checking interval
  intersection at entry. Explicit energy changes must be on the intended side of EER.
- A plain-water reference is opt-in. The four-digit millilitre field is a product
  format. It defines neither a recommended volume nor a safe intake. No all-source
  estimate is copied to the plain-water counter.

## Rechecks

`WeightPolicy` takes the surviving series with measurement instants, local dates and
explicit confirmations. A jump greater than 3% in at most 24 hours calls for
verification. This product heuristic simplifies the
[smart-scale cohort method](https://www.jmir.org/2021/6/e25529/). It must never
delete the observation. For adults aged 20+ planning a reduction, check a decrease
over 3–6 months exceeding 10% or exceeding 5% with BMI below 20 against the
[unintentional-loss criteria in NICE CG32 §1.3.1](https://www.nice.org.uk/guidance/cg32/resources/nutrition-supportfor-adults-oral-nutrition-support-enteral-tube-feeding-and-parenteralnutrition-pdf-975383198917#page=10).
Request clarification before considering this progress.

A first credible crossing pauses the program. Explicit confirmation or another
crossing on a separate local date within seven days only offers maintenance. A
5% change since acceptance prompts recalculation even without crossing. Neither
rule changes an accepted target or rewrites a closed day.

`UnsafeGoalTest`, `AssessmentPolicyTest` and `WeightPolicyTest` cover these decisions.
Run `./gradlew :backend:services:health:domain:test`.

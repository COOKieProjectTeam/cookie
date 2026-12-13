import tailwindcss from "@tailwindcss/vite";
import type { StorybookConfig } from "@storybook/react-vite";
import { mergeConfig } from "vite";

export default {
  framework: "@storybook/react-vite",
  stories: ["../src/**/*.{mdx,stories.tsx}"],
  addons: ["@storybook/addon-docs", "@storybook/addon-a11y"],
  viteFinal: (config) => mergeConfig(config, { plugins: [tailwindcss()] }),
} satisfies StorybookConfig;

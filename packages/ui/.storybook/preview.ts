import type { Preview } from "@storybook/react-vite";
import "./preview.css";

export default {
  parameters: { a11y: { test: "error" } },
} satisfies Preview;

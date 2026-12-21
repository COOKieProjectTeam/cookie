import { index, route, type RouteConfig } from "@react-router/dev/routes";

export default [
  index("./index-route.tsx"),
  route("verify", "./verify-route.tsx"),
  route("verify-email", "./verify-route.tsx", { id: "verify-email" }),
] satisfies RouteConfig;

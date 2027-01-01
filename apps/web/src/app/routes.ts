import { index, route, type RouteConfig } from "@react-router/dev/routes";

export default [
  index("./index-route.tsx"),
  route("login", "./login-route.tsx"),
  route("signup", "./signup-route.tsx"),
  route("verify-email", "./verify-email-route.tsx"),
  route("forgot-password", "./forgot-password-route.tsx"),
  route("account", "./account-route.tsx"),
] satisfies RouteConfig;

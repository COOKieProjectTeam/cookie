import { Link } from "react-router";
import { useSession } from "@/entities/session";

export function HomePage() {
  const { status, snapshot } = useSession();
  return (
    <main>
      <h1>Ritoma</h1>
      <nav aria-label="Аккаунт">
        {status === "ready" && snapshot?.authenticated ? (
          <Link to="/account">Мой аккаунт</Link>
        ) : (
          <>
            <Link to="/login">Войти</Link>
            <Link to="/signup">Зарегистрироваться</Link>
            <Link to="/forgot-password">Восстановить пароль</Link>
          </>
        )}
      </nav>
    </main>
  );
}

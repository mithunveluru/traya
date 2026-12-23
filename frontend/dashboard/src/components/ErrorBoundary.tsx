import { Component, type ErrorInfo, type ReactNode } from "react";
import { Button, Card } from "./ui";

/**
 * The last line of defence. Without it a render error blanks the screen with
 * no way back — during an incident that is the worst possible failure mode.
 * Recovery is offered before explanation, and the stack is available but not
 * shouted.
 */
export default class ErrorBoundary extends Component<
  { children: ReactNode },
  { error: Error | null }
> {
  state: { error: Error | null } = { error: null };

  static getDerivedStateFromError(error: Error) {
    return { error };
  }

  componentDidCatch(error: Error, info: ErrorInfo) {
    console.error("Unhandled render error", error, info.componentStack);
  }

  render() {
    const { error } = this.state;
    if (!error) return this.props.children;

    return (
      <div className="flex min-h-screen items-center justify-center px-4">
        <Card accent="crit" className="w-full max-w-lg p-6">
          <h1 className="text-[15px] font-medium text-ink">This view stopped responding</h1>
          <p className="mt-1.5 text-[13px] leading-relaxed text-ink-2">
            The rest of Traya is unaffected — your incidents and telemetry are untouched. Reload to
            get back to work, and send this message along if it keeps happening.
          </p>
          <div className="mt-5 flex items-center gap-2">
            <Button variant="primary" onClick={() => window.location.reload()}>
              Reload
            </Button>
            <Button onClick={() => this.setState({ error: null })}>Try again</Button>
          </div>
          <details className="mt-4">
            <summary className="cursor-pointer text-[12px] text-ink-3 hover:text-ink-2">
              Technical detail
            </summary>
            <pre className="mt-2 overflow-x-auto whitespace-pre-wrap font-mono text-[11px] leading-relaxed text-ink-2">
              {error.message}
            </pre>
          </details>
        </Card>
      </div>
    );
  }
}

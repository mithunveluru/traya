import * as React from "react";
import { cn } from "@/lib/utils";

/**
 * The one text input. Deliberately diverges from shadcn's native-props shape:
 * every call site in this product wants the value, never the event, so
 * `onChange` hands over a string.
 */
export interface InputProps extends Omit<
  React.InputHTMLAttributes<HTMLInputElement>,
  "onChange" | "value"
> {
  value: string;
  onChange: (value: string) => void;
  ariaLabel?: string;
}

const Input = React.forwardRef<HTMLInputElement, InputProps>(
  ({ className, value, onChange, ariaLabel, ...props }, ref) => (
    <input
      ref={ref}
      value={value}
      aria-label={ariaLabel}
      onChange={(e) => onChange(e.target.value)}
      className={cn(
        "h-9 rounded-[var(--radius-control)] border border-control-border bg-surface px-3 text-sm text-ink shadow-[var(--shadow-raise)] transition-colors placeholder:text-ink-3 hover:border-brand/40 disabled:cursor-not-allowed disabled:opacity-50",
        className,
      )}
      {...props}
    />
  ),
);
Input.displayName = "Input";

export { Input };

import { useId, type ReactNode } from "react";
import * as LabelPrimitive from "@radix-ui/react-label";
import { cn } from "@/lib/utils";

/**
 * A labelled control with room for help and an error. Wires `id`,
 * `aria-describedby` and `aria-invalid` so a form field is announced with its
 * label and its problem, rather than leaving the association to be
 * remembered at each call site.
 *
 * `children` receives the id to bind — every control here takes plain props,
 * so the render-prop is the smallest thing that guarantees the link.
 */
export function Field({
  label,
  help,
  error,
  required,
  className,
  children,
}: {
  label: string;
  help?: ReactNode;
  error?: string;
  required?: boolean;
  className?: string;
  children: (props: {
    id: string;
    "aria-describedby": string | undefined;
    "aria-invalid": boolean | undefined;
  }) => ReactNode;
}) {
  const id = useId();
  const helpId = help ? `${id}-help` : undefined;
  const errorId = error ? `${id}-error` : undefined;
  const describedBy = [errorId, helpId].filter(Boolean).join(" ") || undefined;

  return (
    <div className={cn("flex flex-col gap-1.5", className)}>
      <LabelPrimitive.Root htmlFor={id} className="text-[13px] font-medium text-ink">
        {label}
        {required && (
          <span aria-hidden className="ml-0.5 text-crit">
            *
          </span>
        )}
      </LabelPrimitive.Root>
      {children({ id, "aria-describedby": describedBy, "aria-invalid": error ? true : undefined })}
      {help && !error && (
        <p id={helpId} className="text-[12px] leading-relaxed text-ink-3">
          {help}
        </p>
      )}
      {error && (
        <p id={errorId} className="text-[12px] leading-relaxed text-crit">
          {error}
        </p>
      )}
    </div>
  );
}

import { useMemo } from "react";
import { Trash2 } from "lucide-react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import type { ColumnDef } from "@tanstack/react-table";
import { Controller, useForm } from "react-hook-form";
import { zodResolver } from "@hookform/resolvers/zod";
import { z } from "zod";
import { api, type Suppression, type Webhook } from "../api";
import { Button, Card, DataTable, ErrorState, Field, Input, Section } from "./ui";
import { isAdmin, isResponder } from "../lib/session";

function isoMinutesFromNow(minutes: number): string {
  return new Date(Date.now() + minutes * 60_000).toISOString();
}

/** Where incident notifications go, and the windows in which they should not. */
export default function NotificationSettings() {
  return (
    <>
      {isAdmin() && <Webhooks />}
      {isResponder() && <Suppressions />}
    </>
  );
}

/* ── Endpoints ───────────────────────────────────────────── */

const webhookSchema = z.object({
  url: z
    .string()
    .min(1, "An endpoint URL is required.")
    .url("That isn’t a valid URL — include the scheme, e.g. https://.")
    .refine((v) => v.startsWith("https://") || v.startsWith("http://"), {
      message: "Only http and https endpoints can be called.",
    }),
  secret: z.string().optional(),
});
type WebhookForm = z.infer<typeof webhookSchema>;

function Webhooks() {
  const queryClient = useQueryClient();
  const { data: hooks, error: failed } = useQuery({
    queryKey: ["webhooks"],
    queryFn: () => api.webhooks().then((r) => r.data),
  });

  const {
    control,
    handleSubmit,
    reset,
    formState: { errors, isSubmitting },
    setError,
  } = useForm<WebhookForm>({
    resolver: zodResolver(webhookSchema),
    defaultValues: { url: "", secret: "" },
  });

  const disable = useMutation({
    mutationFn: (id: string) => api.disableWebhook(id),
    onSuccess: () => queryClient.invalidateQueries({ queryKey: ["webhooks"] }),
  });

  // a fresh array identity makes TanStack rebuild the whole column model
  const columns = useMemo<ColumnDef<Webhook>[]>(
    () => [
      {
        id: "url",
        accessorKey: "url",
        header: "Endpoint",
        enableHiding: false,
        cell: ({ row }) => (
          <span className="font-mono text-[12.5px] text-ink-2">{row.original.url}</span>
        ),
      },
      {
        id: "state",
        accessorFn: (h) => (h.enabled ? "enabled" : "disabled"),
        header: "State",
        size: 100,
        cell: ({ row }) => (
          <span className={row.original.enabled ? "text-ok" : "text-ink-3"}>
            {row.original.enabled ? "enabled" : "disabled"}
          </span>
        ),
      },
      {
        id: "actions",
        header: "",
        size: 60,
        enableSorting: false,
        enableHiding: false,
        cell: ({ row }) =>
          row.original.enabled && (
            <Button
              size="sm"
              variant="ghost"
              aria-label={`Disable ${row.original.url}`}
              onClick={() => disable.mutate(row.original.id)}
            >
              <Trash2 size={14} />
            </Button>
          ),
      },
    ],
    [disable],
  );

  const onSubmit = handleSubmit(async (values) => {
    try {
      await api.createWebhook(values.url.trim(), (values.secret ?? "").trim());
      reset();
      queryClient.invalidateQueries({ queryKey: ["webhooks"] });
    } catch (e) {
      setError("root", { message: String(e instanceof Error ? e.message : e) });
    }
  });

  return (
    <Section
      title="Notification endpoints"
      hint="one POST per lifecycle transition, signed when a secret is set"
    >
      {failed ? (
        <ErrorState>Couldn’t load the configured endpoints.</ErrorState>
      ) : (
        <div className="flex flex-col gap-4">
          <Card className="overflow-hidden">
            {hooks && hooks.length > 0 ? (
              <DataTable
                data={hooks}
                columns={columns}
                caption="Configured notification endpoints"
              />
            ) : (
              <p className="px-5 py-4 text-[13px] text-ink-2">
                No endpoint configured — incidents are detected and analysed, but nobody is told.
              </p>
            )}
          </Card>

          <Card className="p-5">
            <form className="flex flex-wrap items-end gap-3" onSubmit={onSubmit}>
              <Field
                label="Endpoint URL"
                error={errors.url?.message}
                required
                className="min-w-64 flex-1"
              >
                {(props) => (
                  <Controller
                    control={control}
                    name="url"
                    render={({ field }) => (
                      <Input
                        {...props}
                        value={field.value}
                        onChange={field.onChange}
                        onBlur={field.onBlur}
                        placeholder="https://hooks.example.com/traya"
                      />
                    )}
                  />
                )}
              </Field>
              <Field
                label="Signing secret"
                help="Write-only — it signs the payload and is never read back."
                className="w-56"
              >
                {(props) => (
                  <Controller
                    control={control}
                    name="secret"
                    render={({ field }) => (
                      <Input
                        {...props}
                        value={field.value ?? ""}
                        onChange={field.onChange}
                        placeholder="Optional"
                      />
                    )}
                  />
                )}
              </Field>
              <Button variant="primary" type="submit" disabled={isSubmitting}>
                Add endpoint
              </Button>
            </form>
            {errors.root && <p className="mt-2 text-[12px] text-crit">{errors.root.message}</p>}
          </Card>
        </div>
      )}
    </Section>
  );
}

/* ── Maintenance windows ─────────────────────────────────── */

const suppressionSchema = z.object({
  service: z.string().optional(),
  reason: z.string().min(1, "Say what this window is for — it shows up in the audit trail."),
  minutes: z.coerce
    .number({ message: "Duration must be a number of minutes." })
    .int("Use whole minutes.")
    .positive("Duration must be greater than zero.")
    .max(10080, "Windows longer than a week have to be renewed deliberately."),
});
type SuppressionForm = z.input<typeof suppressionSchema>;

function Suppressions() {
  const queryClient = useQueryClient();
  const { data: windows, error: failed } = useQuery({
    queryKey: ["suppressions"],
    queryFn: () => api.suppressions().then((r) => r.data),
  });

  const {
    control,
    handleSubmit,
    reset,
    formState: { errors, isSubmitting },
    setError,
  } = useForm<SuppressionForm>({
    resolver: zodResolver(suppressionSchema),
    defaultValues: { service: "", reason: "", minutes: 60 },
  });

  const remove = useMutation({
    mutationFn: (id: string) => api.deleteSuppression(id),
    onSuccess: () => queryClient.invalidateQueries({ queryKey: ["suppressions"] }),
  });

  const columns = useMemo<ColumnDef<Suppression>[]>(
    () => [
      {
        id: "scope",
        accessorFn: (w) => w.service_name ?? "whole tenant",
        header: "Scope",
        enableHiding: false,
        cell: ({ row }) => (
          <span className="text-ink-2">{row.original.service_name ?? "whole tenant"}</span>
        ),
      },
      {
        id: "reason",
        accessorKey: "reason",
        header: "Reason",
        enableHiding: false,
        cell: ({ row }) => <span className="text-ink">{row.original.reason}</span>,
      },
      {
        id: "until",
        accessorKey: "ends_at",
        header: "Until",
        size: 190,
        cell: ({ row }) => (
          <span className="tnum font-mono text-[12px] text-ink-2">
            {row.original.ends_at.replace("T", " ").slice(0, 19)}
          </span>
        ),
      },
      {
        id: "actions",
        header: "",
        size: 60,
        enableSorting: false,
        enableHiding: false,
        cell: ({ row }) => (
          <Button
            size="sm"
            variant="ghost"
            aria-label={`End ${row.original.reason}`}
            onClick={() => remove.mutate(row.original.id)}
          >
            <Trash2 size={14} />
          </Button>
        ),
      },
    ],
    [remove],
  );

  const onSubmit = handleSubmit(async (values) => {
    try {
      await api.createSuppression({
        service: String(values.service ?? "").trim() || undefined,
        reason: String(values.reason).trim(),
        startsAt: new Date().toISOString(),
        endsAt: isoMinutesFromNow(Number(values.minutes)),
      });
      reset();
      queryClient.invalidateQueries({ queryKey: ["suppressions"] });
    } catch (e) {
      setError("root", { message: String(e instanceof Error ? e.message : e) });
    }
  });

  return (
    <Section title="Maintenance windows" hint="silences notification, never detection">
      {failed ? (
        <ErrorState>Couldn’t load the maintenance windows.</ErrorState>
      ) : (
        <div className="flex flex-col gap-4">
          <Card className="overflow-hidden">
            {windows && windows.length > 0 ? (
              <DataTable data={windows} columns={columns} caption="Active maintenance windows" />
            ) : (
              <p className="px-5 py-4 text-[13px] text-ink-2">
                No window is active. Every incident notifies normally.
              </p>
            )}
          </Card>

          <Card className="p-5">
            <form className="flex flex-wrap items-end gap-3" onSubmit={onSubmit}>
              <Field
                label="Service"
                help="Leave blank to silence the whole tenant."
                className="w-52"
              >
                {(props) => (
                  <Controller
                    control={control}
                    name="service"
                    render={({ field }) => (
                      <Input
                        {...props}
                        value={field.value ?? ""}
                        onChange={field.onChange}
                        placeholder="All services"
                      />
                    )}
                  />
                )}
              </Field>
              <Field
                label="Reason"
                error={errors.reason?.message}
                required
                className="min-w-52 flex-1"
              >
                {(props) => (
                  <Controller
                    control={control}
                    name="reason"
                    render={({ field }) => (
                      <Input
                        {...props}
                        value={field.value ?? ""}
                        onChange={field.onChange}
                        onBlur={field.onBlur}
                        placeholder="e.g. db migration"
                      />
                    )}
                  />
                )}
              </Field>
              <Field label="Minutes" error={errors.minutes?.message} className="w-28">
                {(props) => (
                  <Controller
                    control={control}
                    name="minutes"
                    render={({ field }) => (
                      <Input
                        {...props}
                        inputMode="numeric"
                        value={String(field.value ?? "")}
                        onChange={field.onChange}
                        onBlur={field.onBlur}
                        className="tnum"
                      />
                    )}
                  />
                )}
              </Field>
              <Button variant="primary" type="submit" disabled={isSubmitting}>
                Silence
              </Button>
            </form>
            {errors.root && <p className="mt-2 text-[12px] text-crit">{errors.root.message}</p>}
          </Card>
        </div>
      )}
    </Section>
  );
}

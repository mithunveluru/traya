import { useEffect, useMemo, useState } from "react";
import { Link } from "react-router-dom";
import { Server } from "lucide-react";
import { api, type ServiceInfo } from "../api";
import {
  Card,
  EmptyState,
  ErrorState,
  HealthDot,
  PageHeader,
  SearchField,
  Table,
  TableSkeleton,
  Td,
  Th,
  Tr,
} from "../components/ui";

/** Every discovered service and its rolling health, worst first. */
export default function Services() {
  const [services, setServices] = useState<ServiceInfo[] | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [query, setQuery] = useState("");

  useEffect(() => {
    api
      .services()
      .then((r) => setServices(r.data))
      .catch((e) => setError(String(e)));
  }, []);

  const rows = useMemo(() => {
    const term = query.trim().toLowerCase();
    return (services ?? [])
      .filter((s) => (term ? s.name.toLowerCase().includes(term) : true))
      .sort((a, b) => (a.health ?? 1) - (b.health ?? 1));
  }, [services, query]);

  if (error) return <ErrorState>{error}</ErrorState>;

  return (
    <div className="rise">
      <PageHeader
        title="Services"
        description="Discovered automatically from telemetry. Health is derived from the error rate and latency of every call into a service."
        actions={
          <SearchField
            value={query}
            onChange={setQuery}
            placeholder="Filter services"
            className="w-60"
          />
        }
      />

      {services === null ? (
        <TableSkeleton rows={5} cols={4} />
      ) : rows.length === 0 ? (
        <EmptyState
          icon={<Server size={20} />}
          title={query ? `No service named “${query}”` : "No services yet"}
          description="A service appears here the first time it sends telemetry through the gateway — no manual registration required."
        />
      ) : (
        <Card className="overflow-hidden">
          <Table>
            <thead>
              <tr>
                <Th className="w-[46px]" />
                <Th>Service</Th>
                <Th className="w-[130px]">Status</Th>
                <Th className="w-[110px]">Health</Th>
                <Th className="w-[150px]">Open incidents</Th>
              </tr>
            </thead>
            <tbody>
              {rows.map((service) => (
                <Tr key={service.id}>
                  <Td className="pr-0">
                    <HealthDot health={service.health} />
                  </Td>
                  <Td className="font-medium text-ink">{service.name}</Td>
                  <Td className="capitalize text-[13px] text-ink-2">{service.status}</Td>
                  <Td>
                    <div className="flex items-center gap-2">
                      <div className="h-1 w-14 overflow-hidden rounded-full bg-sunken">
                        <div
                          className="h-full rounded-full transition-all duration-500"
                          style={{
                            width: `${(service.health ?? 0) * 100}%`,
                            background:
                              (service.health ?? 1) >= 0.9
                                ? "var(--color-ok)"
                                : (service.health ?? 1) >= 0.6
                                  ? "var(--color-warn)"
                                  : "var(--color-crit)",
                          }}
                        />
                      </div>
                      <span className="text-[13px] text-ink-2 tnum">
                        {service.health == null ? "—" : `${(service.health * 100).toFixed(0)}%`}
                      </span>
                    </div>
                  </Td>
                  <Td>
                    {service.open_incidents.length === 0 ? (
                      <span className="text-[13px] text-ink-3">None</span>
                    ) : (
                      <Link
                        to={`/incidents/${service.open_incidents[0]}`}
                        className="text-[13px] font-medium text-crit hover:underline"
                      >
                        {service.open_incidents.length} open
                      </Link>
                    )}
                  </Td>
                </Tr>
              ))}
            </tbody>
          </Table>
        </Card>
      )}
    </div>
  );
}

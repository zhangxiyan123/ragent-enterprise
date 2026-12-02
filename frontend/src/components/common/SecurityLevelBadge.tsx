import { Shield, ShieldAlert, ShieldCheck, ShieldOff } from "lucide-react";
import { Badge } from "@/components/ui/badge";
import { cn } from "@/lib/utils";

export const SECURITY_LEVEL_OPTIONS = [
  { value: "1", code: 1, label: "L1 公开", description: "全员可见" },
  { value: "2", code: 2, label: "L2 内部", description: "正式员工及以上可见" },
  { value: "3", code: 3, label: "L3 机密", description: "主管/经理及以上可见" },
  { value: "4", code: 4, label: "L4 绝密", description: "高管/核心管理员可见" },
] as const;

export function getSecurityLevelMeta(level?: number | null) {
  const code = level && level >= 1 && level <= 4 ? level : 1;
  switch (code) {
    case 4:
      return {
        code: 4,
        label: "L4 绝密",
        className: "border-rose-200 bg-rose-50 text-rose-700",
        Icon: ShieldAlert,
      };
    case 3:
      return {
        code: 3,
        label: "L3 机密",
        className: "border-amber-200 bg-amber-50 text-amber-700",
        Icon: Shield,
      };
    case 2:
      return {
        code: 2,
        label: "L2 内部",
        className: "border-sky-200 bg-sky-50 text-sky-700",
        Icon: ShieldCheck,
      };
    default:
      return {
        code: 1,
        label: "L1 公开",
        className: "border-emerald-200 bg-emerald-50 text-emerald-700",
        Icon: ShieldOff,
      };
  }
}

export function SecurityLevelBadge({
  level,
  className,
}: {
  level?: number | null;
  className?: string;
}) {
  const { label, className: tone, Icon } = getSecurityLevelMeta(level);
  return (
    <Badge variant="outline" className={cn("inline-flex items-center gap-1 font-medium", tone, className)}>
      <Icon className="h-3 w-3" />
      <span>{label}</span>
    </Badge>
  );
}

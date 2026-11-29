import { useEffect, useRef, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { api } from '@/shared/api/client';
import { Bell } from '@/shared/icons';
import { cn } from '@/shared/lib/cn';
import { shortDate } from '@/shared/lib/format';
import { useAuth } from '@/shared/auth/AuthContext';

type StaffNotification = {
  id: string;
  type: string;
  title: string;
  body: string;
  href: string | null;
  readAt: string | null;
  createdAt: string;
};

type ListResponse = {
  unread: number;
  items: StaffNotification[];
};

/**
 * Header bell for seller staff. Platform admins have no tenant, so the
 * control stays quiet. Works while the company is read-only (mark-read is
 * allowed by SubscriptionGuard).
 */
export function NotificationsBell({ className }: { className?: string }) {
  const { user } = useAuth();
  const navigate = useNavigate();
  const qc = useQueryClient();
  const [open, setOpen] = useState(false);
  const root = useRef<HTMLDivElement>(null);

  const enabled = !!user?.tenantId;
  const { data } = useQuery({
    queryKey: ['notifications'],
    queryFn: async () => (await api.get<ListResponse>('/notifications')).data,
    enabled,
    refetchInterval: 60_000,
    retry: false,
  });

  const markRead = useMutation({
    mutationFn: async (id: string) => api.post(`/notifications/${id}/read`),
    onSuccess: () => qc.invalidateQueries({ queryKey: ['notifications'] }),
  });
  const markAll = useMutation({
    mutationFn: async () => api.post('/notifications/read-all'),
    onSuccess: () => qc.invalidateQueries({ queryKey: ['notifications'] }),
  });

  useEffect(() => {
    if (!open) return;
    const onDoc = (e: MouseEvent) => {
      if (!root.current?.contains(e.target as Node)) setOpen(false);
    };
    const onKey = (e: KeyboardEvent) => e.key === 'Escape' && setOpen(false);
    document.addEventListener('mousedown', onDoc);
    document.addEventListener('keydown', onKey);
    return () => {
      document.removeEventListener('mousedown', onDoc);
      document.removeEventListener('keydown', onKey);
    };
  }, [open]);

  if (!enabled) {
    return (
      <button type="button" className={className} aria-label="Notifications" disabled>
        <Bell className="h-4 w-4" />
      </button>
    );
  }

  const unread = data?.unread ?? 0;
  const items = data?.items ?? [];

  return (
    <div ref={root} className="relative">
      <button
        type="button"
        className={cn(className, 'relative')}
        aria-label="Notifications"
        aria-expanded={open}
        onClick={() => setOpen((v) => !v)}
      >
        <Bell className="h-4 w-4" />
        {unread > 0 ? (
          <span className="absolute -right-0.5 -top-0.5 flex h-3.5 min-w-3.5 items-center justify-center rounded-full bg-brand-600 px-0.5 text-[9px] font-semibold text-white">
            {unread > 9 ? '9+' : unread}
          </span>
        ) : null}
      </button>

      {open ? (
        <div
          role="dialog"
          aria-label="Notifications"
          className="absolute right-0 top-[calc(100%+8px)] z-50 w-[min(22rem,calc(100vw-2rem))] overflow-hidden rounded-xl2 border border-line bg-surface shadow-lg"
        >
          <div className="flex items-center justify-between border-b border-line-soft px-3.5 py-2.5">
            <p className="text-sm font-semibold text-ink">Notifications</p>
            {unread > 0 ? (
              <button
                type="button"
                className="text-xs font-medium text-brand-600 hover:underline"
                onClick={() => markAll.mutate()}
              >
                Mark all read
              </button>
            ) : null}
          </div>
          <ul className="max-h-80 overflow-y-auto">
            {!items.length ? (
              <li className="px-3.5 py-8 text-center text-sm text-muted">No notifications yet.</li>
            ) : (
              items.map((n) => (
                <li key={n.id}>
                  <button
                    type="button"
                    className={cn(
                      'block w-full px-3.5 py-3 text-left transition hover:bg-hover',
                      !n.readAt && 'bg-brand-600/[0.04]',
                    )}
                    onClick={() => {
                      if (!n.readAt) markRead.mutate(n.id);
                      if (n.href) {
                        navigate(n.href);
                        setOpen(false);
                      }
                    }}
                  >
                    <p className="text-[13px] font-semibold text-ink">{n.title}</p>
                    <p className="mt-0.5 text-[12.5px] leading-snug text-muted">{n.body}</p>
                    <p className="mt-1 text-[11px] text-faint">{shortDate(n.createdAt)}</p>
                  </button>
                </li>
              ))
            )}
          </ul>
        </div>
      ) : null}
    </div>
  );
}

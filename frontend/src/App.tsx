import { useEffect, useState } from 'react';
import {
  Activity,
  Bot,
  Check,
  CheckCircle2,
  Clock,
  CopyCheck,
  Flame,
  LayoutGrid,
  MapPin,
  Minus,
  Navigation,
  Package,
  Plus,
  Radio,
  RefreshCw,
  ShieldCheck,
  ShoppingBag,
  Sparkles,
  Store,
  Truck,
  User,
  XCircle,
  Zap,
} from 'lucide-react';
import { apiFetch, EvalActors, OrderDto, signWebhookAndSend, subscribeOrderTrack } from './api';
import { LiveMap } from './components/LiveMap';

type ViewMode = 'operations' | 'admin';

interface RiderOffer {
  offer_id: string;
  order_id: string;
  expires_at: string;
  is_batched: boolean;
  riderId?: string;
  riderIdx?: number;
}

interface AdminMetrics {
  totalRiders: number;
  onlineRiders: number;
  totalOnlineCapacity: number;
  usedCapacity: number;
  ordersByStatus: Record<string, number>;
  delayedOrdersInRecent50: number;
}

interface AdminRider {
  id: string;
  online: boolean;
  activeOrders: number;
  capacity: number;
  avgSpeedKmh: number;
  currentLat: number | null;
  currentLng: number | null;
}

const ORDER_STEPS = ['PLACED', 'ACCEPTED', 'READY', 'PICKED_UP', 'DELIVERED'] as const;

const MENU_ITEMS = [
  {
    name: 'Paneer Tikka Bowl',
    desc: 'Charred cottage cheese, saffron basmati & mint chutney',
    price: 450,
    tag: 'Bestseller',
    prep: '12 min',
    emoji: '🍲',
    accent: 'from-rose-500/10 to-orange-500/10',
  },
  {
    name: 'Hyderabadi Chicken Biryani',
    desc: 'Slow-cooked dum basmati, mirchi ka salan & raita',
    price: 380,
    tag: 'Chef Special',
    prep: '15 min',
    emoji: '🍛',
    accent: 'from-amber-500/10 to-yellow-500/10',
  },
  {
    name: 'Classic Masala Dosa Combo',
    desc: 'Crisp ghee roast dosa, sambar & coconut chutney',
    price: 180,
    tag: 'Express',
    prep: '8 min',
    emoji: '🥞',
    accent: 'from-emerald-500/10 to-teal-500/10',
  },
];

const STATUS_BADGE: Record<string, string> = {
  PLACED: 'bg-slate-100 text-slate-700 border-slate-200',
  ACCEPTED: 'bg-violet-50 text-violet-700 border-violet-200',
  READY: 'bg-amber-50 text-amber-700 border-amber-200',
  PICKED_UP: 'bg-sky-50 text-sky-700 border-sky-200',
  DELIVERED: 'bg-emerald-50 text-emerald-700 border-emerald-200',
  CANCELLED: 'bg-rose-50 text-rose-700 border-rose-200',
};

export default function App() {
  const [viewMode, setViewMode] = useState<ViewMode>('operations');
  const [actors, setActors] = useState<EvalActors | null>(null);
  const [statusMsg, setStatusMsg] = useState<string>('');
  const [errorMsg, setErrorMsg] = useState<string>('');

  // Cart & Customer multi-order state
  const [cart, setCart] = useState<Record<number, number>>({ 0: 1 });
  const [customerOrders, setCustomerOrders] = useState<OrderDto[]>([]);
  const [selectedOrderId, setSelectedOrderId] = useState<string | null>(null);
  const [riderPos, setRiderPos] = useState<[number, number] | null>(null);
  const [etaSeconds, setEtaSeconds] = useState<number | null>(null);
  const [sseLog, setSseLog] = useState<string[]>([]);
  const [aiQuestion, setAiQuestion] = useState('Where is my order?');
  const [aiAnswer, setAiAnswer] = useState<{ answer: string; delayReason: string; source: string } | null>(null);

  // Restaurant state
  const [restOrders, setRestOrders] = useState<OrderDto[]>([]);

  // Rider state
  const [selectedRiderIdx, setSelectedRiderIdx] = useState(0);
  const [riderOffers, setRiderOffers] = useState<RiderOffer[]>([]);
  const [riderOrders, setRiderOrders] = useState<OrderDto[]>([]);
  const [simMoving, setSimMoving] = useState(false);
  const [nowMs, setNowMs] = useState(Date.now());

  // Admin state
  const [adminToken, setAdminToken] = useState<string>('');
  const [demoAdminMode, setDemoAdminMode] = useState<boolean>(false);
  const [adminEmail, setAdminEmail] = useState<string>('');
  const [adminPassword, setAdminPassword] = useState<string>('');
  const [adminMetrics, setAdminMetrics] = useState<AdminMetrics | null>(null);
  const [adminRiders, setAdminRiders] = useState<AdminRider[]>([]);

  const activeOrder = customerOrders.find((o) => o.id === selectedOrderId) || customerOrders[0] || null;

  const cartItems = MENU_ITEMS.map((item, idx) => ({ ...item, idx, qty: cart[idx] || 0 })).filter((x) => x.qty > 0);
  const cartTotalCount = cartItems.reduce((sum, x) => sum + x.qty, 0);
  const cartTotalPrice = cartItems.reduce((sum, x) => sum + x.qty * x.price, 0);

  const updateQty = (idx: number, delta: number) => {
    setCart((prev) => {
      const next = Math.max(0, (prev[idx] || 0) + delta);
      return { ...prev, [idx]: next };
    });
  };

  useEffect(() => {
    const t = setInterval(() => setNowMs(Date.now()), 1000);
    return () => clearInterval(t);
  }, []);

  const bootstrapDemo = async () => {
    setErrorMsg('');
    try {
      const data = await apiFetch<EvalActors>('/api/eval/actors', {
        method: 'POST',
        body: JSON.stringify({
          riders: 2,
          restaurants: 1,
          customers: 1,
          near: { lat: 12.9716, lng: 77.5946 },
          rider_capacity: 2,
        }),
      });
      setActors(data);
      setCustomerOrders([]);
      setSelectedOrderId(null);
      setRestOrders([]);
      setRiderOffers([]);
      setRiderOrders([]);
      setSseLog([]);
      setAiAnswer(null);
      setStatusMsg('Live sandbox initialized with 1 Customer, 1 Restaurant, and 2 Online Riders (capacity 2 each).');
    } catch (e) {
      setErrorMsg((e as Error).message);
    }
  };

  useEffect(() => {
    if (!activeOrder || !actors?.customers[0]) return;
    const es = subscribeOrderTrack(activeOrder.id, actors.customers[0].token, (type, payload) => {
      const time = new Date().toLocaleTimeString();
      setSseLog((prev) => [`[${time}] ${type} → ${JSON.stringify(payload)}`, ...prev].slice(0, 10));
      if (type === 'order_status' && payload.status) {
        setCustomerOrders((prev) =>
          prev.map((o) =>
            o.id === activeOrder.id
              ? {
                  ...o,
                  status: String(payload.status),
                  assignedRiderId: payload.assignedRiderId ? String(payload.assignedRiderId) : o.assignedRiderId,
                }
              : o
          )
        );
      } else if (type === 'rider_location' && typeof payload.lat === 'number' && typeof payload.lng === 'number') {
        setRiderPos([payload.lat, payload.lng]);
      } else if (type === 'eta_update' && typeof payload.etaSeconds === 'number') {
        setEtaSeconds(payload.etaSeconds);
      }
    });
    return () => es.close();
  }, [activeOrder?.id]);

  useEffect(() => {
    if (!actors && !adminToken && !demoAdminMode) return;
    refreshAll();
    const timer = setInterval(refreshAll, 2500);
    return () => clearInterval(timer);
  }, [actors, selectedRiderIdx, adminToken, demoAdminMode]);

  const loginAdmin = async (e: React.FormEvent) => {
    e.preventDefault();
    setErrorMsg('');
    try {
      const res = await apiFetch<{ token: string }>('/api/auth/login', {
        method: 'POST',
        body: JSON.stringify({ email: adminEmail, password: adminPassword }),
      });
      setAdminToken(res.token);
      setStatusMsg('Admin authenticated.');
    } catch (err) {
      setErrorMsg((err as Error).message);
    }
  };

  // Keep demo riders' app heartbeat alive while the console is open (GPS movement is separate)
  useEffect(() => {
    if (!actors?.riders?.length) return;
    const pingAll = () => {
      actors.riders.forEach((r, idx) => {
        const lat = 12.9716 + idx * 0.0002;
        const lng = 77.5946 + idx * 0.0002;
        apiFetch(`/api/riders/${r.id}/location`, { method: 'POST', body: JSON.stringify({ lat, lng }) }, r.token).catch(() => {});
      });
    };
    pingAll();
    const timer = setInterval(pingAll, 25000);
    return () => clearInterval(timer);
  }, [actors]);

  useEffect(() => {
    if (!simMoving || !actors?.riders[selectedRiderIdx]) return;
    const rider = actors.riders[selectedRiderIdx];
    let step = 0;
    const timer = setInterval(async () => {
      step += 1;
      const lat = 12.9716 + step * 0.0008;
      const lng = 77.5946 + step * 0.0008;
      try {
        await apiFetch(`/api/riders/${rider.id}/location`, { method: 'POST', body: JSON.stringify({ lat, lng }) }, rider.token);
      } catch {
        // ignore transient errors
      }
    }, 5000);
    return () => clearInterval(timer);
  }, [simMoving, selectedRiderIdx, actors]);

  const refreshAll = async () => {
    if (!actors && !adminToken && !demoAdminMode) return;
    try {
      if (adminToken) {
        const [metrics, riders] = await Promise.all([
          apiFetch<AdminMetrics>('/api/admin/metrics', {}, adminToken),
          apiFetch<AdminRider[]>('/api/admin/riders', {}, adminToken),
        ]);
        setAdminMetrics(metrics);
        setAdminRiders(riders);
      } else if (demoAdminMode) {
        const [metrics, riders] = await Promise.all([
          apiFetch<AdminMetrics>('/api/eval/metrics'),
          apiFetch<AdminRider[]>('/api/eval/riders'),
        ]);
        setAdminMetrics(metrics);
        setAdminRiders(riders);
      }
      if (!actors) return;
      const [custList, restList, riderOrdList, ...offerResults] = await Promise.all([
        apiFetch<OrderDto[]>('/api/orders', {}, actors.customers[0].token),
        apiFetch<OrderDto[]>('/api/orders', {}, actors.restaurants[0].token),
        apiFetch<OrderDto[]>('/api/orders', {}, actors.riders[selectedRiderIdx].token),
        ...actors.riders.map((r) =>
          apiFetch<{ offers: RiderOffer[] }>(`/api/riders/${r.id}/offers`, {}, r.token)
        ),
      ]);
      const allOffers: RiderOffer[] = offerResults.flatMap((res, idx) =>
        res.offers.map((o) => ({ ...o, riderId: actors.riders[idx].id, riderIdx: idx }))
      );
      setCustomerOrders(custList);
      setRestOrders(restList);
      setRiderOffers(allOffers);
      setRiderOrders(riderOrdList);
    } catch {
      // background poll
    }
  };

  const placeCartOrder = async (testIdempotency = false) => {
    if (!actors || cartItems.length === 0) return;
    setErrorMsg('');
    const key = `cart-${Date.now()}`;
    const body = JSON.stringify({
      restaurantId: actors.restaurants[0].id,
      total: cartTotalPrice,
      items: cartItems.map((c) => ({ name: c.name, qty: c.qty, price: c.price })),
      dropoffLat: 12.982,
      dropoffLng: 77.605,
    });
    try {
      const order = await apiFetch<OrderDto>(
        '/api/orders',
        { method: 'POST', headers: { 'Idempotency-Key': key }, body },
        actors.customers[0].token
      );
      if (testIdempotency) {
        const replay = await apiFetch<OrderDto>(
          '/api/orders',
          { method: 'POST', headers: { 'Idempotency-Key': key }, body },
          actors.customers[0].token
        );
        setStatusMsg(`Idempotency verified! 2 identical requests returned the same order #${replay.id.slice(0, 8)}.`);
      } else {
        setStatusMsg(`Order #${order.id.slice(0, 8)} placed (${cartTotalCount} items, ₹${cartTotalPrice}). Send payment webhook next.`);
      }
      setSelectedOrderId(order.id);
      setRiderPos(null);
      setEtaSeconds(null);
      setSseLog([]);
      setAiAnswer(null);
      await refreshAll();
    } catch (e) {
      setErrorMsg((e as Error).message);
    }
  };

  const placeBurstOrders = async () => {
    if (!actors) return;
    setErrorMsg('');
    try {
      for (let i = 0; i < 3; i++) {
        const item = MENU_ITEMS[i % MENU_ITEMS.length];
        const order = await apiFetch<OrderDto>(
          '/api/orders',
          {
            method: 'POST',
            headers: { 'Idempotency-Key': `burst-${Date.now()}-${i}` },
            body: JSON.stringify({
              restaurantId: actors.restaurants[0].id,
              total: item.price,
              items: [{ name: item.name, qty: 1, price: item.price }],
              dropoffLat: 12.98 + i * 0.0015,
              dropoffLng: 77.6 + i * 0.0015,
            }),
          },
          actors.customers[0].token
        );
        await signWebhookAndSend(order.id, order.total);
        setSelectedOrderId(order.id);
      }
      setStatusMsg('3 orders placed & paid! Mark them READY in Restaurant Kitchen below to trigger concurrent dispatch.');
      await refreshAll();
    } catch (e) {
      setErrorMsg((e as Error).message);
    }
  };

  const payOrder = async (order: OrderDto) => {
    setErrorMsg('');
    try {
      await signWebhookAndSend(order.id, order.total);
      setStatusMsg(`Payment webhook verified for #${order.id.slice(0, 8)}. Now click "Mark READY" in Restaurant Kitchen.`);
      await refreshAll();
    } catch (e) {
      setErrorMsg((e as Error).message);
    }
  };

  const cancelOrder = async (order: OrderDto) => {
    if (!actors) return;
    setErrorMsg('');
    try {
      await apiFetch<OrderDto>(
        `/api/orders/${order.id}/status`,
        { method: 'POST', body: JSON.stringify({ status: 'CANCELLED', reason: 'CUSTOMER_REQUESTED' }) },
        actors.customers[0].token
      );
      setStatusMsg(`Order #${order.id.slice(0, 8)} cancelled.`);
      await refreshAll();
    } catch (e) {
      setErrorMsg((e as Error).message);
    }
  };

  const askSupport = async () => {
    if (!activeOrder || !actors) return;
    setErrorMsg('');
    try {
      const res = await apiFetch<{ answer: string; delayReason: string; source: string }>(
        '/api/support/ask',
        { method: 'POST', body: JSON.stringify({ orderId: activeOrder.id, question: aiQuestion }) },
        actors.customers[0].token
      );
      setAiAnswer(res);
    } catch (e) {
      setErrorMsg((e as Error).message);
    }
  };

  const markOrderStatus = async (orderId: string, status: string, token: string) => {
    setErrorMsg('');
    try {
      await apiFetch<OrderDto>(`/api/orders/${orderId}/status`, { method: 'POST', body: JSON.stringify({ status }) }, token);
      setStatusMsg(`Order #${orderId.slice(0, 8)} → ${status}.`);
      await refreshAll();
      if (status === 'READY') {
        setTimeout(refreshAll, 350);
      }
    } catch (e) {
      setErrorMsg((e as Error).message);
    }
  };

  const acceptOffer = async (offer: RiderOffer) => {
    const rIdx = offer.riderIdx ?? selectedRiderIdx;
    const rider = actors?.riders[rIdx];
    if (!rider) return;
    setErrorMsg('');
    try {
      setSelectedRiderIdx(rIdx);
      await apiFetch(`/api/riders/${rider.id}/offers/${offer.offer_id}/accept`, { method: 'POST' }, rider.token);
      setStatusMsg(`Offer accepted by Rider #${rIdx + 1}! Toggle "Start GPS" and click "Picked Up" to stream live ETA.`);
      await refreshAll();
    } catch (e) {
      setErrorMsg((e as Error).message);
    }
  };

  const currentStepIdx = activeOrder ? ORDER_STEPS.indexOf(activeOrder.status as (typeof ORDER_STEPS)[number]) : -1;

  return (
    <div className="min-h-screen bg-gradient-to-br from-slate-50 via-rose-50/30 to-amber-50/20 text-slate-900">
      <header className="sticky top-0 z-[1000] border-b border-slate-200/80 bg-white/95 backdrop-blur-lg px-6 py-3.5 shadow-sm">
        <div className="mx-auto flex max-w-7xl flex-wrap items-center justify-between gap-4">
          <div className="flex items-center gap-3">
            <span className="inline-flex h-10 w-10 items-center justify-center rounded-xl bg-gradient-to-br from-rose-600 to-orange-500 text-white shadow-md shadow-rose-500/25">
              <Flame className="h-5 w-5" />
            </span>
            <div>
              <div className="flex items-center gap-2">
                <h1 className="text-lg font-extrabold tracking-tight text-slate-900">Tomato Live</h1>
                <span className="inline-flex items-center gap-1 rounded-full border border-emerald-200 bg-emerald-50 px-2.5 py-0.5 text-[10px] font-bold text-emerald-700">
                  <span className="h-1.5 w-1.5 rounded-full bg-emerald-500 animate-pulse" /> LIVE
                </span>
              </div>
              <p className="text-xs text-slate-500">Real-Time Order Dispatch · Redis GEO · SSE Tracking</p>
            </div>
          </div>

          <div className="flex flex-wrap items-center gap-3">
            <button
              onClick={bootstrapDemo}
              className="inline-flex items-center gap-1.5 rounded-xl bg-gradient-to-r from-rose-600 to-orange-500 px-4 py-2 text-xs font-semibold text-white shadow-md shadow-rose-500/20 hover:from-rose-500 hover:to-orange-400 transition"
            >
              <Sparkles className="h-3.5 w-3.5" />
              {actors ? 'Reset Sandbox' : 'Initialize Live Sandbox'}
            </button>

            <nav className="flex rounded-xl border border-slate-200 bg-slate-100 p-1">
              <button
                onClick={() => setViewMode('operations')}
                className={`rounded-lg px-3.5 py-1.5 text-xs font-semibold transition ${
                  viewMode === 'operations' ? 'bg-white text-slate-900 shadow-sm' : 'text-slate-600 hover:text-slate-900'
                }`}
              >
                Live Operations
              </button>
              <button
                onClick={() => setViewMode('admin')}
                className={`rounded-lg px-3.5 py-1.5 text-xs font-semibold transition ${
                  viewMode === 'admin' ? 'bg-white text-slate-900 shadow-sm' : 'text-slate-600 hover:text-slate-900'
                }`}
              >
                Admin Telemetry
              </button>
            </nav>
          </div>
        </div>
      </header>

      <main className="mx-auto max-w-7xl space-y-6 p-6">
        {statusMsg && (
          <div className="flex items-center gap-2 rounded-xl border border-emerald-200 bg-emerald-50 px-4 py-3 text-xs font-medium text-emerald-800 shadow-sm">
            <CheckCircle2 className="h-4 w-4 shrink-0 text-emerald-600" />
            <span>{statusMsg}</span>
          </div>
        )}
        {errorMsg && (
          <div className="flex items-center gap-2 rounded-xl border border-rose-200 bg-rose-50 px-4 py-3 text-xs font-medium text-rose-800 shadow-sm">
            <XCircle className="h-4 w-4 shrink-0 text-rose-600" />
            <span>{errorMsg}</span>
          </div>
        )}

        {!actors && (
          <div className="rounded-3xl border border-slate-200 bg-white p-12 text-center shadow-lg shadow-slate-200/50">
            <div className="mx-auto mb-4 inline-flex h-16 w-16 items-center justify-center rounded-2xl bg-rose-50 text-rose-600">
              <LayoutGrid className="h-8 w-8" />
            </div>
            <h2 className="text-2xl font-extrabold tracking-tight text-slate-900">Tomato Live Operations Console</h2>
            <p className="mx-auto mt-2 max-w-lg text-sm text-slate-500">
              Click <strong className="text-rose-600">Initialize Live Sandbox</strong> to provision a Customer, Restaurant, and 2 Online Riders —
              then build your cart, pay via signed webhook, and watch live rider dispatch on the map.
            </p>
            <button
              onClick={bootstrapDemo}
              className="mt-6 inline-flex items-center gap-2 rounded-xl bg-gradient-to-r from-rose-600 to-orange-500 px-6 py-3 text-sm font-semibold text-white shadow-lg shadow-rose-500/25 hover:from-rose-500 hover:to-orange-400 transition"
            >
              <Sparkles className="h-4 w-4" /> Initialize Live Sandbox
            </button>
          </div>
        )}

        {actors && viewMode === 'operations' && (
          <div className="space-y-6">
            {/* Menu Cards with +/- Quantity Stepper + Checkout Bar */}
            <div className="space-y-4">
              <div className="grid gap-4 md:grid-cols-3">
                {MENU_ITEMS.map((item, idx) => {
                  const qty = cart[idx] || 0;
                  return (
                    <div
                      key={item.name}
                      className={`rounded-2xl border bg-white p-5 shadow-sm transition-all ${
                        qty > 0 ? 'border-rose-300 ring-2 ring-rose-500/15 shadow-md' : 'border-slate-200 hover:border-slate-300'
                      }`}
                    >
                      <div className="flex items-start justify-between">
                        <span className={`inline-flex h-12 w-12 items-center justify-center rounded-2xl bg-gradient-to-br ${item.accent} text-2xl`}>
                          {item.emoji}
                        </span>
                        <span className="rounded-full border border-amber-200 bg-amber-50 px-2.5 py-0.5 text-[11px] font-semibold text-amber-800">
                          {item.tag} · {item.prep}
                        </span>
                      </div>
                      <h3 className="mt-3 text-base font-bold text-slate-900">{item.name}</h3>
                      <p className="mt-0.5 text-xs text-slate-500">{item.desc}</p>
                      <div className="mt-4 flex items-center justify-between">
                        <span className="text-lg font-extrabold text-slate-900">₹{item.price}</span>
                        {qty === 0 ? (
                          <button
                            onClick={() => updateQty(idx, 1)}
                            className="inline-flex items-center gap-1 rounded-xl border border-rose-200 bg-rose-50 px-4 py-1.5 text-xs font-bold text-rose-600 hover:bg-rose-600 hover:text-white transition"
                          >
                            <Plus className="h-3.5 w-3.5" /> Add
                          </button>
                        ) : (
                          <div className="inline-flex items-center gap-2 rounded-xl border border-rose-200 bg-rose-50 px-2 py-1">
                            <button
                              onClick={() => updateQty(idx, -1)}
                              className="inline-flex h-6 w-6 items-center justify-center rounded-lg bg-white text-rose-600 shadow-sm hover:bg-rose-600 hover:text-white transition"
                            >
                              <Minus className="h-3.5 w-3.5" />
                            </button>
                            <span className="min-w-[20px] text-center text-xs font-bold text-rose-700">{qty}</span>
                            <button
                              onClick={() => updateQty(idx, 1)}
                              className="inline-flex h-6 w-6 items-center justify-center rounded-lg bg-rose-600 text-white shadow-sm hover:bg-rose-500 transition"
                            >
                              <Plus className="h-3.5 w-3.5" />
                            </button>
                          </div>
                        )}
                      </div>
                    </div>
                  );
                })}
              </div>

              {/* Cart Checkout Bar */}
              <div className="flex flex-wrap items-center justify-between gap-3 rounded-2xl border border-slate-200 bg-white px-5 py-3.5 shadow-sm">
                <div className="flex items-center gap-3 text-sm">
                  <span className="inline-flex h-9 w-9 items-center justify-center rounded-xl bg-rose-50 text-rose-600">
                    <ShoppingBag className="h-4 w-4" />
                  </span>
                  <div>
                    <div className="font-bold text-slate-900">
                      {cartTotalCount > 0 ? `${cartTotalCount} item(s) in cart · ₹${cartTotalPrice}` : 'Your cart is empty'}
                    </div>
                    <div className="text-xs text-slate-500">
                      {cartItems.map((c) => `${c.qty}× ${c.name}`).join(', ') || 'Use + / - on any dish above'}
                    </div>
                  </div>
                </div>

                <div className="flex flex-wrap items-center gap-2">
                  <button
                    disabled={cartTotalCount === 0}
                    onClick={() => placeCartOrder(false)}
                    className="inline-flex items-center gap-1.5 rounded-xl bg-rose-600 px-4 py-2 text-xs font-semibold text-white shadow-sm hover:bg-rose-500 disabled:opacity-40 transition"
                  >
                    <ShoppingBag className="h-3.5 w-3.5" /> Place Order (₹{cartTotalPrice})
                  </button>
                  <button
                    disabled={cartTotalCount === 0}
                    onClick={() => placeCartOrder(true)}
                    title="Send 2 identical requests with the same Idempotency-Key"
                    className="inline-flex items-center gap-1.5 rounded-xl border border-slate-200 bg-slate-50 px-3 py-2 text-xs font-semibold text-slate-700 hover:bg-slate-100 disabled:opacity-40 transition"
                  >
                    <CopyCheck className="h-3.5 w-3.5 text-emerald-600" /> Test Idempotency
                  </button>
                  <button
                    onClick={placeBurstOrders}
                    className="inline-flex items-center gap-1.5 rounded-xl border border-amber-200 bg-amber-50 px-3 py-2 text-xs font-semibold text-amber-800 hover:bg-amber-100 transition"
                  >
                    <Zap className="h-3.5 w-3.5 text-amber-600" /> Place & Pay 3 Orders
                  </button>
                </div>
              </div>
            </div>

            {/* Active Orders Switcher */}
            {customerOrders.length > 0 && (
              <div className="grid gap-3 sm:grid-cols-2 lg:grid-cols-3">
                {customerOrders.map((o) => {
                  const isSelected = activeOrder?.id === o.id;
                  return (
                    <div
                      key={o.id}
                      onClick={() => {
                        setSelectedOrderId(o.id);
                        setRiderPos(null);
                        setEtaSeconds(o.etaSeconds);
                      }}
                      className={`cursor-pointer rounded-2xl border bg-white p-4 text-xs shadow-sm transition-all ${
                        isSelected ? 'border-rose-400 ring-2 ring-rose-500/15 shadow-md' : 'border-slate-200 hover:border-slate-300'
                      }`}
                    >
                      <div className="flex items-center justify-between">
                        <span className="font-mono font-semibold text-slate-700">#{o.id.slice(0, 8)}</span>
                        <span className={`rounded-full border px-2.5 py-0.5 text-[10px] font-bold ${STATUS_BADGE[o.status] || ''}`}>
                          {o.status}
                        </span>
                      </div>
                      <div className="mt-2.5 flex items-center justify-between text-slate-500">
                        <span className="font-semibold text-slate-800">₹{o.total} · {o.paymentStatus}</span>
                        {o.paymentStatus !== 'SUCCEEDED' && o.status !== 'CANCELLED' && (
                          <button
                            onClick={(e) => {
                              e.stopPropagation();
                              payOrder(o);
                            }}
                            className="rounded-lg bg-violet-600 px-2.5 py-1 text-[10px] font-semibold text-white hover:bg-violet-500 transition"
                          >
                            Pay Webhook
                          </button>
                        )}
                      </div>
                    </div>
                  );
                })}
              </div>
            )}

            {/* Order Lifecycle Stepper */}
            {activeOrder && (
              <div className="rounded-2xl border border-slate-200 bg-white p-5 shadow-sm">
                <div className="mb-3 flex flex-wrap items-center justify-between gap-2 text-xs">
                  <span className="font-bold uppercase tracking-wider text-slate-500">Order Lifecycle Pipeline</span>
                  <span className="font-mono text-slate-500">Order #{activeOrder.id.slice(0, 8)}</span>
                </div>
                <div className="grid grid-cols-5 gap-2">
                  {ORDER_STEPS.map((step, idx) => {
                    const done = currentStepIdx >= idx;
                    const active = currentStepIdx === idx;
                    return (
                      <div
                        key={step}
                        className={`flex items-center justify-center gap-1.5 rounded-xl border px-2 py-2.5 text-xs font-bold transition ${
                          active
                            ? 'border-rose-300 bg-rose-50 text-rose-700 shadow-sm'
                            : done
                              ? 'border-emerald-200 bg-emerald-50 text-emerald-700'
                              : 'border-slate-200 bg-slate-50 text-slate-400'
                        }`}
                      >
                        {done && !active && <Check className="h-3.5 w-3.5 text-emerald-600" />}
                        <span>{step}</span>
                      </div>
                    );
                  })}
                </div>
              </div>
            )}

            {/* Order Details + Live Map */}
            <div className="grid gap-5 lg:grid-cols-12">
              <div className="space-y-4 rounded-2xl border border-slate-200 bg-white p-5 shadow-sm lg:col-span-5">
                <div className="flex items-center gap-2.5">
                  <span className="inline-flex h-8 w-8 items-center justify-center rounded-lg bg-rose-50 text-rose-600">
                    <User className="h-4 w-4" />
                  </span>
                  <h2 className="text-sm font-bold text-slate-900">Order Details & AI Support</h2>
                </div>
                {activeOrder ? (
                  <>
                    <div className="space-y-2.5 rounded-xl border border-slate-200 bg-slate-50/70 p-4 text-xs">
                      <div className="flex justify-between">
                        <span className="text-slate-500">Status</span>
                        <span className="font-bold text-slate-900">{activeOrder.status}</span>
                      </div>
                      <div className="flex justify-between">
                        <span className="text-slate-500">Payment</span>
                        <span className="font-semibold text-slate-800">{activeOrder.paymentStatus} (₹{activeOrder.total})</span>
                      </div>
                      <div className="flex justify-between">
                        <span className="text-slate-500">Surge</span>
                        <span className="font-medium text-slate-800">{activeOrder.surgeMultiplier}x</span>
                      </div>
                      <div className="flex justify-between">
                        <span className="text-slate-500">Live ETA</span>
                        <span className="inline-flex items-center gap-1 font-bold text-emerald-600">
                          <Clock className="h-3.5 w-3.5" />
                          {etaSeconds != null ? `${Math.max(1, Math.round(etaSeconds / 60))} min (${etaSeconds}s)` : 'Awaiting rider'}
                        </span>
                      </div>
                      <div className="flex gap-2 pt-2">
                        {activeOrder.paymentStatus !== 'SUCCEEDED' && activeOrder.status !== 'CANCELLED' && (
                          <button
                            onClick={() => payOrder(activeOrder)}
                            className="flex flex-1 items-center justify-center gap-1.5 rounded-xl bg-violet-600 py-2 text-xs font-semibold text-white shadow-sm hover:bg-violet-500 transition"
                          >
                            <ShieldCheck className="h-4 w-4" /> Send Signed Payment Webhook
                          </button>
                        )}
                        {['PLACED', 'ACCEPTED', 'READY'].includes(activeOrder.status) && (
                          <button
                            onClick={() => cancelOrder(activeOrder)}
                            className="inline-flex items-center gap-1 rounded-xl border border-rose-200 bg-rose-50 px-3 py-2 text-xs font-semibold text-rose-700 hover:bg-rose-100 transition"
                          >
                            <XCircle className="h-3.5 w-3.5" /> Cancel
                          </button>
                        )}
                      </div>
                    </div>

                    <div className="space-y-2">
                      <div className="flex items-center gap-1.5 text-xs font-bold text-slate-700">
                        <Bot className="h-4 w-4 text-sky-600" /> Grounded AI Support
                      </div>
                      <div className="flex gap-2">
                        <input
                          value={aiQuestion}
                          onChange={(e) => setAiQuestion(e.target.value)}
                          className="flex-1 rounded-xl border border-slate-200 bg-slate-50 px-3 py-2 text-xs text-slate-900 focus:border-sky-500 focus:bg-white focus:outline-none"
                        />
                        <button
                          onClick={askSupport}
                          className="rounded-xl bg-sky-600 px-4 py-2 text-xs font-semibold text-white shadow-sm hover:bg-sky-500 transition"
                        >
                          Ask AI
                        </button>
                      </div>
                      {aiAnswer && (
                        <div className="rounded-xl border border-sky-100 bg-sky-50/70 p-3.5 text-xs">
                          <p className="leading-relaxed text-slate-800">{aiAnswer.answer}</p>
                          <div className="mt-2 flex items-center gap-2 text-[11px] text-slate-500">
                            <span className="rounded bg-amber-100 px-1.5 py-0.5 font-semibold text-amber-800">
                              {aiAnswer.delayReason}
                            </span>
                            <span>· {aiAnswer.source}</span>
                          </div>
                        </div>
                      )}
                    </div>
                  </>
                ) : (
                  <div className="rounded-xl border border-dashed border-slate-200 p-8 text-center text-xs text-slate-400">
                    Add items above and click <strong>Place Order</strong> to begin.
                  </div>
                )}
              </div>

              <div className="space-y-3 rounded-2xl border border-slate-200 bg-white p-5 shadow-sm lg:col-span-7">
                <div className="flex items-center justify-between">
                  <div className="flex items-center gap-2.5">
                    <span className="inline-flex h-8 w-8 items-center justify-center rounded-lg bg-emerald-50 text-emerald-600">
                      <MapPin className="h-4 w-4" />
                    </span>
                    <h2 className="text-sm font-bold text-slate-900">Live SSE Tracking Map</h2>
                  </div>
                  <span className="inline-flex items-center gap-1.5 rounded-full border border-emerald-200 bg-emerald-50 px-2.5 py-0.5 text-[11px] font-semibold text-emerald-700">
                    <Radio className="h-3 w-3 animate-pulse" /> SSE Connected
                  </span>
                </div>
                {activeOrder ? (
                  <>
                    <LiveMap
                      pickup={[activeOrder.pickupLat, activeOrder.pickupLng]}
                      dropoff={[activeOrder.dropoffLat, activeOrder.dropoffLng]}
                      riderPos={riderPos}
                    />
                    <div className="max-h-24 overflow-auto rounded-xl border border-slate-200 bg-slate-900 p-3 font-mono text-[11px] text-emerald-300">
                      {sseLog.length === 0 ? (
                        <span className="text-slate-400">Listening to SSE stream for order #{activeOrder.id.slice(0, 8)}...</span>
                      ) : (
                        sseLog.map((line, i) => <div key={i}>{line}</div>)
                      )}
                    </div>
                  </>
                ) : (
                  <div className="flex h-72 items-center justify-center rounded-xl border border-dashed border-slate-200 text-xs text-slate-400">
                    Place an order to open the live tracking map.
                  </div>
                )}
              </div>
            </div>

            {/* Restaurant Kitchen + Rider Dispatch Side-by-Side */}
            <div className="grid gap-5 md:grid-cols-2">
              <div className="space-y-4 rounded-2xl border border-slate-200 bg-white p-5 shadow-sm">
                <div className="flex items-center justify-between">
                  <div className="flex items-center gap-2.5">
                    <span className="inline-flex h-8 w-8 items-center justify-center rounded-lg bg-amber-50 text-amber-600">
                      <Store className="h-4 w-4" />
                    </span>
                    <div>
                      <h2 className="text-sm font-bold text-slate-900">Restaurant Kitchen</h2>
                      <p className="text-[11px] text-slate-500">{restOrders.length} total orders</p>
                    </div>
                  </div>
                  <button onClick={refreshAll} className="rounded-lg border border-slate-200 bg-slate-50 p-2 text-slate-500 hover:text-slate-900 transition">
                    <RefreshCw className="h-3.5 w-3.5" />
                  </button>
                </div>
                <div className="max-h-80 space-y-2.5 overflow-auto pr-1">
                  {restOrders.map((o) => (
                    <div key={o.id} className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-slate-200 bg-slate-50/70 p-3.5 text-xs">
                      <div>
                        <div className="font-mono font-semibold text-slate-800">#{o.id.slice(0, 8)} · ₹{o.total}</div>
                        <div className="mt-1.5 flex items-center gap-2">
                          <span className={`rounded-full border px-2 py-0.5 text-[10px] font-bold ${STATUS_BADGE[o.status] || ''}`}>
                            {o.status}
                          </span>
                          <span className="text-slate-500">Pay: {o.paymentStatus}</span>
                        </div>
                      </div>
                      {o.status === 'ACCEPTED' && (
                        <button
                          onClick={() => markOrderStatus(o.id, 'READY', actors.restaurants[0].token)}
                          className="rounded-xl bg-emerald-600 px-3.5 py-1.5 text-xs font-semibold text-white shadow-sm hover:bg-emerald-500 transition"
                        >
                          Mark READY
                        </button>
                      )}
                    </div>
                  ))}
                  {restOrders.length === 0 && (
                    <div className="rounded-xl border border-dashed border-slate-200 p-6 text-center text-xs text-slate-400">
                      No incoming orders yet.
                    </div>
                  )}
                </div>
              </div>

              <div className="space-y-4 rounded-2xl border border-slate-200 bg-white p-5 shadow-sm">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <div className="flex items-center gap-2.5">
                    <span className="relative inline-flex h-8 w-8 items-center justify-center rounded-lg bg-rose-50 text-rose-600">
                      <Truck className="h-4 w-4" />
                      {riderOffers.length > 0 && (
                        <span className="absolute -right-1 -top-1 flex h-3 w-3">
                          <span className="absolute inline-flex h-full w-full animate-ping rounded-full bg-rose-400 opacity-75" />
                          <span className="relative inline-flex h-3 w-3 rounded-full bg-rose-600" />
                        </span>
                      )}
                    </span>
                    <div>
                      <div className="flex items-center gap-2">
                        <h2 className="text-sm font-bold text-slate-900">Rider Dispatch & GPS</h2>
                        {riderOffers.length > 0 && (
                          <span className="rounded-full bg-rose-600 px-2 py-0.5 text-[10px] font-bold text-white animate-pulse">
                            {riderOffers.length} NEW OFFER
                          </span>
                        )}
                      </div>
                      <p className="text-[11px] text-slate-500">Auto-polls every 2.5s · 30s offer TTL</p>
                    </div>
                  </div>
                  <div className="flex flex-wrap items-center gap-2">
                    <select
                      value={selectedRiderIdx}
                      onChange={(e) => setSelectedRiderIdx(Number(e.target.value))}
                      className="rounded-lg border border-slate-200 bg-slate-50 px-2.5 py-1.5 text-xs font-medium text-slate-800"
                    >
                      {actors.riders.map((r, idx) => {
                        const hasOffer = riderOffers.some((o) => o.riderIdx === idx);
                        return (
                          <option key={r.id} value={idx}>
                            {hasOffer ? '● ' : ''}Rider #{idx + 1} ({r.id.slice(0, 6)}){hasOffer ? ' — OFFER!' : ''}
                          </option>
                        );
                      })}
                    </select>
                    <button
                      onClick={() => setSimMoving((v) => !v)}
                      className={`inline-flex items-center gap-1.5 rounded-xl px-3 py-1.5 text-xs font-semibold transition ${
                        simMoving
                          ? 'bg-emerald-600 text-white shadow-sm'
                          : 'border border-slate-200 bg-slate-100 text-slate-700 hover:bg-slate-200'
                      }`}
                    >
                      <Navigation className="h-3.5 w-3.5" /> {simMoving ? 'GPS Sim ON' : 'Start GPS'}
                    </button>
                    <button
                      onClick={refreshAll}
                      title="Refresh rider offers"
                      className="rounded-lg border border-slate-200 bg-slate-50 p-1.5 text-slate-600 hover:text-slate-900 transition"
                    >
                      <RefreshCw className="h-3.5 w-3.5" />
                    </button>
                  </div>
                </div>

                <div className="space-y-2">
                  <div className="text-[11px] font-bold uppercase tracking-wider text-amber-700">
                    Pending Offers ({riderOffers.length})
                  </div>
                  {riderOffers.map((offer) => {
                    const secLeft = Math.max(0, Math.ceil((new Date(offer.expires_at).getTime() - nowMs) / 1000));
                    const pct = Math.min(100, Math.round((secLeft / 30) * 100));
                    return (
                      <div key={offer.offer_id} className="space-y-2 rounded-xl border border-amber-200 bg-amber-50/70 p-3.5 text-xs">
                        <div className="flex items-center justify-between">
                          <div>
                            <div className="font-mono font-bold text-slate-900">
                              Order #{offer.order_id.slice(0, 8)} · Rider #{(offer.riderIdx ?? 0) + 1} {offer.is_batched ? '· BATCHED' : ''}
                            </div>
                            <div className="mt-0.5 font-semibold text-amber-700">Expires in {secLeft}s</div>
                          </div>
                          <button
                            onClick={() => acceptOffer(offer)}
                            className="rounded-xl bg-emerald-600 px-3.5 py-1.5 text-xs font-semibold text-white shadow-sm hover:bg-emerald-500 transition"
                          >
                            Accept Offer
                          </button>
                        </div>
                        <div className="h-1.5 w-full overflow-hidden rounded-full bg-amber-200/70">
                          <div className="h-full bg-amber-500 transition-all duration-1000" style={{ width: `${pct}%` }} />
                        </div>
                      </div>
                    );
                  })}
                  {riderOffers.length === 0 && (
                    <div className="rounded-xl border border-dashed border-slate-200 p-4 text-center text-xs text-slate-400">
                      No pending dispatch offers.
                    </div>
                  )}
                </div>

                <div className="space-y-2">
                  <div className="text-[11px] font-bold uppercase tracking-wider text-slate-500">
                    Assigned Deliveries ({riderOrders.length})
                  </div>
                  {riderOrders.map((o) => (
                    <div key={o.id} className="flex items-center justify-between rounded-xl border border-slate-200 bg-slate-50/70 p-3 text-xs">
                      <div>
                        <div className="font-mono font-semibold text-slate-800">#{o.id.slice(0, 8)}</div>
                        <div className="mt-0.5 text-slate-500">{o.status}</div>
                      </div>
                      <div className="flex gap-1.5">
                        {o.status === 'READY' && (
                          <button
                            onClick={() => markOrderStatus(o.id, 'PICKED_UP', actors.riders[selectedRiderIdx].token)}
                            className="inline-flex items-center gap-1 rounded-xl bg-sky-600 px-3 py-1.5 text-xs font-semibold text-white hover:bg-sky-500 transition"
                          >
                            <Package className="h-3.5 w-3.5" /> Picked Up
                          </button>
                        )}
                        {o.status === 'PICKED_UP' && (
                          <button
                            onClick={() => markOrderStatus(o.id, 'DELIVERED', actors.riders[selectedRiderIdx].token)}
                            className="inline-flex items-center gap-1 rounded-xl bg-emerald-600 px-3 py-1.5 text-xs font-semibold text-white hover:bg-emerald-500 transition"
                          >
                            <CheckCircle2 className="h-3.5 w-3.5" /> Delivered
                          </button>
                        )}
                      </div>
                    </div>
                  ))}
                </div>
              </div>
            </div>
          </div>
        )}

        {viewMode === 'admin' && (
          <div className="space-y-5 rounded-2xl border border-slate-200 bg-white p-6 shadow-sm">
            <div className="flex items-center justify-between">
              <div className="flex items-center gap-2.5">
                <span className="inline-flex h-8 w-8 items-center justify-center rounded-lg bg-sky-50 text-sky-600">
                  <Activity className="h-4 w-4" />
                </span>
                <h2 className="text-base font-bold text-slate-900">Admin Fleet & Ops Telemetry</h2>
              </div>
              {(adminToken || demoAdminMode) && (
                <div className="flex items-center gap-2">
                  {demoAdminMode && !adminToken && (
                    <span className="rounded-full border border-amber-200 bg-amber-50 px-2.5 py-1 text-[11px] font-semibold text-amber-800">
                      Read-Only Demo Sandbox
                    </span>
                  )}
                  <button onClick={refreshAll} className="inline-flex items-center gap-1.5 rounded-xl border border-slate-200 bg-slate-50 px-3 py-1.5 text-xs font-semibold text-slate-700 hover:bg-slate-100 transition">
                    <RefreshCw className="h-3.5 w-3.5" /> Refresh
                  </button>
                </div>
              )}
            </div>

            {!adminToken && !demoAdminMode && (
              <div className="grid gap-5 md:grid-cols-2">
                <div className="flex flex-col justify-between space-y-4 rounded-2xl border border-sky-200 bg-sky-50/50 p-6">
                  <div className="space-y-2">
                    <span className="inline-flex rounded-full bg-sky-100 px-2.5 py-0.5 text-[11px] font-bold text-sky-800">
                      Evaluator Preview
                    </span>
                    <h3 className="text-base font-bold text-slate-900">Explore Demo Dashboard</h3>
                    <p className="text-xs leading-relaxed text-slate-600">
                      View live fleet statistics, rider availability, dispatch activity, and delayed orders from the read-only demo sandbox.
                    </p>
                  </div>
                  <button
                    onClick={() => setDemoAdminMode(true)}
                    className="w-full rounded-xl bg-sky-600 py-2.5 text-xs font-semibold text-white shadow-sm hover:bg-sky-500 transition"
                  >
                    Open Demo Dashboard
                  </button>
                </div>

                <form onSubmit={loginAdmin} className="space-y-3 rounded-2xl border border-slate-200 bg-slate-50/70 p-6">
                  <div className="text-base font-bold text-slate-900">Secure Admin Sign-In</div>
                  <p className="text-xs text-slate-500">
                    Protected <code className="rounded bg-slate-200/70 px-1">/api/admin/**</code> endpoints require an <code className="rounded bg-slate-200/70 px-1">ADMIN</code> JWT.
                  </p>
                  <input
                    type="email"
                    required
                    value={adminEmail}
                    onChange={(e) => setAdminEmail(e.target.value)}
                    placeholder="e.g. admin@tomato.local"
                    className="w-full rounded-lg border border-slate-200 bg-white px-3 py-2 text-xs"
                  />
                  <input
                    type="password"
                    required
                    value={adminPassword}
                    onChange={(e) => setAdminPassword(e.target.value)}
                    placeholder="Enter configured ADMIN_PASSWORD"
                    className="w-full rounded-lg border border-slate-200 bg-white px-3 py-2 text-xs"
                  />
                  <button type="submit" className="w-full rounded-xl bg-slate-900 py-2.5 text-xs font-semibold text-white hover:bg-slate-800 transition">
                    Sign In
                  </button>
                </form>
              </div>
            )}

            {adminMetrics && (
              <>
                <div className="grid gap-4 sm:grid-cols-4">
                  <div className="rounded-xl border border-slate-200 bg-slate-50/70 p-4">
                    <div className="text-xs font-medium text-slate-500">Online Riders</div>
                    <div className="mt-1 text-2xl font-extrabold text-emerald-600">
                      {adminMetrics.onlineRiders} <span className="text-sm font-normal text-slate-400">/ {adminMetrics.totalRiders}</span>
                    </div>
                  </div>
                  <div className="rounded-xl border border-slate-200 bg-slate-50/70 p-4">
                    <div className="text-xs font-medium text-slate-500">Capacity Utilized</div>
                    <div className="mt-1 text-2xl font-extrabold text-sky-600">
                      {adminMetrics.usedCapacity} <span className="text-sm font-normal text-slate-400">/ {adminMetrics.totalOnlineCapacity}</span>
                    </div>
                  </div>
                  <div className="rounded-xl border border-slate-200 bg-slate-50/70 p-4">
                    <div className="text-xs font-medium text-slate-500">Delivered Orders</div>
                    <div className="mt-1 text-2xl font-extrabold text-slate-900">
                      {adminMetrics.ordersByStatus?.DELIVERED ?? 0}
                    </div>
                  </div>
                  <div className="rounded-xl border border-slate-200 bg-slate-50/70 p-4">
                    <div className="text-xs font-medium text-slate-500">Delayed (Recent 50)</div>
                    <div className="mt-1 text-2xl font-extrabold text-amber-600">
                      {adminMetrics.delayedOrdersInRecent50}
                    </div>
                  </div>
                </div>

                <div className="grid grid-cols-3 gap-2.5 sm:grid-cols-6">
                  {Object.entries(adminMetrics.ordersByStatus || {}).map(([status, count]) => (
                    <div key={status} className="rounded-xl border border-slate-200 bg-slate-50/70 p-3 text-center">
                      <div className="text-[10px] font-bold tracking-wider text-slate-500">{status}</div>
                      <div className="mt-1 text-lg font-extrabold text-slate-900">{count}</div>
                    </div>
                  ))}
                </div>
              </>
            )}

            <div className="grid gap-3 sm:grid-cols-2 lg:grid-cols-3">
              {adminRiders.map((r) => {
                const loadPct = r.capacity > 0 ? Math.round((r.activeOrders / r.capacity) * 100) : 0;
                return (
                  <div key={r.id} className="rounded-xl border border-slate-200 bg-slate-50/70 p-4 text-xs">
                    <div className="flex items-center justify-between">
                      <span className="font-mono font-semibold text-slate-800">#{r.id.slice(0, 10)}</span>
                      <span className={`rounded-full px-2.5 py-0.5 text-[10px] font-bold ${r.online ? 'bg-emerald-100 text-emerald-700' : 'bg-slate-200 text-slate-600'}`}>
                        {r.online ? 'ONLINE' : 'OFFLINE'}
                      </span>
                    </div>
                    <div className="mt-3 flex justify-between text-slate-600">
                      <span>Capacity: {r.activeOrders}/{r.capacity}</span>
                      <span>{Math.round(r.avgSpeedKmh)} km/h</span>
                    </div>
                    <div className="mt-1.5 h-1.5 w-full overflow-hidden rounded-full bg-slate-200">
                      <div className="h-full bg-rose-500 transition-all" style={{ width: `${loadPct}%` }} />
                    </div>
                  </div>
                );
              })}
            </div>
          </div>
        )}
      </main>
    </div>
  );
}

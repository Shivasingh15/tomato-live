import { useEffect, useRef } from 'react';
import L from 'leaflet';
import 'leaflet/dist/leaflet.css';

interface LiveMapProps {
  pickup: [number, number];
  dropoff: [number, number];
  riderPos: [number, number] | null;
}

export function LiveMap({ pickup, dropoff, riderPos }: LiveMapProps) {
  const containerRef = useRef<HTMLDivElement | null>(null);
  const mapRef = useRef<L.Map | null>(null);
  const riderMarkerRef = useRef<L.CircleMarker | null>(null);
  const routeLineRef = useRef<L.Polyline | null>(null);

  useEffect(() => {
    if (!containerRef.current || mapRef.current) return;
    const map = L.map(containerRef.current, { zoomControl: false }).fitBounds([pickup, dropoff], { padding: [42, 42] });
    L.control.zoom({ position: 'bottomright' }).addTo(map);

    L.tileLayer('https://tile.openstreetmap.org/{z}/{x}/{y}.png', {
      attribution: '&copy; OpenStreetMap contributors',
      maxZoom: 19,
    }).addTo(map);

    L.circleMarker(pickup, {
      radius: 9,
      color: '#ffffff',
      weight: 2.5,
      fillColor: '#f59e0b',
      fillOpacity: 1,
    })
      .bindPopup('Restaurant (Pickup)')
      .addTo(map);

    L.circleMarker(dropoff, {
      radius: 9,
      color: '#ffffff',
      weight: 2.5,
      fillColor: '#10b981',
      fillOpacity: 1,
    })
      .bindPopup('Customer (Dropoff)')
      .addTo(map);

    routeLineRef.current = L.polyline([pickup, dropoff], {
      color: '#e11d48',
      weight: 3,
      dashArray: '7, 8',
      opacity: 0.8,
    }).addTo(map);

    mapRef.current = map;
    return () => {
      map.remove();
      mapRef.current = null;
      riderMarkerRef.current = null;
      routeLineRef.current = null;
    };
  }, [pickup[0], pickup[1], dropoff[0], dropoff[1]]);

  useEffect(() => {
    const map = mapRef.current;
    if (!map || !riderPos) return;
    if (!riderMarkerRef.current) {
      riderMarkerRef.current = L.circleMarker(riderPos, {
        radius: 10,
        color: '#ffffff',
        weight: 3,
        fillColor: '#e11d48',
        fillOpacity: 1,
      })
        .bindPopup('Assigned Rider (Live)')
        .addTo(map);
    } else {
      riderMarkerRef.current.setLatLng(riderPos);
    }
    if (routeLineRef.current) {
      routeLineRef.current.setLatLngs([pickup, riderPos, dropoff]);
    }
    map.panTo(riderPos, { animate: true });
  }, [riderPos]);

  return (
    <div className="relative z-0 space-y-2.5">
      <div ref={containerRef} className="relative z-0 h-72 w-full overflow-hidden rounded-2xl border border-slate-200 shadow-sm" />
      <div className="flex flex-wrap items-center gap-3 text-xs font-medium text-slate-600">
        <span className="inline-flex items-center gap-1.5 rounded-full border border-amber-200 bg-amber-50 px-3 py-1 text-amber-800">
          <span className="h-2.5 w-2.5 rounded-full bg-amber-500" /> Restaurant
        </span>
        <span className="inline-flex items-center gap-1.5 rounded-full border border-rose-200 bg-rose-50 px-3 py-1 text-rose-800">
          <span className="h-2.5 w-2.5 rounded-full bg-rose-600" /> Rider (Live)
        </span>
        <span className="inline-flex items-center gap-1.5 rounded-full border border-emerald-200 bg-emerald-50 px-3 py-1 text-emerald-800">
          <span className="h-2.5 w-2.5 rounded-full bg-emerald-500" /> Customer
        </span>
      </div>
    </div>
  );
}

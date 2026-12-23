// Courier 2.0 states as people read them. Codes come from the native CourierStatus.
// Only the recipient's authenticated receipt is "Entregado"; a copy held by an
// intermediary is "En tránsito". There is no "Leído" until read receipts exist with consent.
const labels = {
  saved: 'Guardado',
  searching: 'Buscando conexión',
  in_transit: 'En tránsito',
  delivered: 'Entregado',
  expired: 'Expirado',
  not_delivered: 'No entregado'
};

export function courierCode(message) {
  if (message?.delivered) return 'delivered';
  return Object.hasOwn(labels, message?.courier) ? message.courier : 'saved';
}

export function courierLabel(message) {
  return labels[courierCode(message)];
}

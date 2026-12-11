class LiveHeader {
  U8 flags;
  I64 counter;
};

union LiveWord {
  U8 low;
  I64 word;
};

I64 UpdateHeader(LiveHeader *h,I64 id,I64 delta) {
  h->flags=id;
  h->counter+=delta;
  return h->counter+h->flags;
}

I64 UpdateLow(LiveWord *w,I64 bits) {
  w->low=bits;
  return w->word;
}

I64 HeaderAt(LiveHeader *headers,I64 i,I64 delta) {
  headers[i].counter+=delta;
  return headers[i].counter;
}

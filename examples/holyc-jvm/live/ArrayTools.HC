I64 BumpCell(I64 *cells,I64 i,I64 delta) {
  cells[i]+=delta;
  return cells[i];
}

I64 SumCells(I64 *cells,I64 n) {
  I64 i=0,total=0;
  while(i<n) {
    total=total+cells[i];
    i++;
  }
  return total;
}

I64 WriteByte(U8 *p,I64 i,I64 x) {
  p[i]=x;
  return p[i];
}

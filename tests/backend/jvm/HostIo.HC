I64 HostIoRoundTrip(I64 *size) {
    U8 *data;
    if (!VFsExists("payload.bin") || VFsIsDir("payload.bin")) return -1;
    if (VFsFSize("payload.bin") != 3) return -2;
    data=VFsFRead("payload.bin",size);
    if (!data || *size != 3 || data[0]!='A'||data[1]!='I'||data[2]!='R'||data[3]) return -3;
    if (!VFsFWrite("copy.bin",data,*size)) return -4;
    Free(data);
    PutS("host io from HolyC\n");
    return __GetTicksHP+__GetTicks+UnixNow;
}

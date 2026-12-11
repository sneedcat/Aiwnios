I64 GraphicsBytes(I64 field) {
  switch(field) {
  case 0: return sizeof(CGrGlbls);
  case 1: return sizeof(CWinMgrGlbls);
  case 2: return sizeof(gr_palette_std);
  case 3: return 64*sizeof(CCPU);
  }
  return 0;
}

I64 GraphicsInspect(I64 field) {
  switch(field) {
  case 0: return gr.scrn_zoom;
  case 1: return gr.dc2->width;
  case 2: return gr.dc2->height;
  case 3: return gr.dc2->width_internal;
  case 4: return gr.sprite_hash->mask;
  case 5: return gr.pen_brushes[9]->width;
  case 6: return gr.to_8_bits[1];
  case 7: return gr.to_8_colors[5];
  case 8: return gr.win_z_buf[5*TEXT_COLS+5];
  case 9: return gr.scrn_image->body;
  case 10: return winmgr.updates;
  case 11: return TaskValidate(Fs) && Fs->gs==Gs && Gs->seth_task==Fs;
  }
  return 0;
}

// Exercise the original text layer with a high font code that changes when
// the original Ctrl+Alt+F keyboard binding switches to the auxiliary font.
U0 GraphicsWriteSample() {
  TextRect(0,TEXT_COLS-1,0,TEXT_ROWS-1,BLUE<<12);
  TextBorder(Fs,5,50,5,20,WHITE+BLUE<<4,TRUE);
  TextLenStr(Fs,6,6,16,(WHITE+BLUE<<4)<<8,"Aiwnios graphics");
  TextChar(Fs,TRUE,21,6,0xC5+(LTGREEN+BLUE<<4)<<8);
}

U0 GraphicsFixtureSetup() {
  sys_winmgr_task=Fs;
  WinHorz(0,TEXT_COLS-1);
  WinVert(0,TEXT_ROWS-1);
  Fs->display_flags|=(1<<DISPLAYf_NO_BORDER)|(1<<DISPLAYf_SHOW);
  gr.dc->win_task=Fs;
  Fs->win_inhibit&=~WIF_SELF_CTRLS;
  WinZBufUpdate;
}

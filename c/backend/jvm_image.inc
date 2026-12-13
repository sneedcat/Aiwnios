#include "backend/aot_inline_bridge.h"
/* A second, opt-in sink for the existing Cmp -> typed CIR -> AIR pipeline.
 * No HCRT source text crosses this boundary. Retain AIR by value until the
 * compiler closes its AOT scope: forward declarations and cycles are legal.
 * Only resolved symbolic edges survive; native addresses never reach disk. */
enum { JVM_IMAGE_LIMIT = 4096 };
typedef struct {
  const HcCHashFun *fun;
  AirJvmCapture body;
  const char *why;
  const uint8_t *entry;
  int seen, checked;
  int callbacks[16];
} AirJvmImageNode;
typedef struct {
  char name[80], descriptor[24];
  unsigned arity;
} AirJvmCallback;
typedef struct {
  uint64_t bits;
  unsigned width;
} AirJvmImageElement;
typedef struct {
  AirJvmImageElement *v;
  size_t count, cap;
  uint64_t bytes;
} AirJvmImageInit;
typedef struct {
  const char *dir;
  FILE *report, *symbols;
  AirJvmGlobalCapture *data;
  AirJvmImageInit *init;
  size_t ndata;
  unsigned ncallbacks;
  AirJvmCallback callbacks[JVM_MODULE_LIMIT+1];
  unsigned char available[JVM_IMAGE_LIMIT];
  AirJvmImageNode *nodes;
  size_t count;
  char *excludes;
  const char *excluded[JVM_MODULE_LIMIT];
  size_t nexcluded;
  int failed;
} AirJvmImage;
static _Thread_local AirJvmImage air_jvm_image;

static const char *air_jvm_image_ident(const char *name) {
  if (!name || !*name || (*name >= '0' && *name <= '9')) return NULL;
  for (size_t i = 0; name[i]; ++i) {
    char x = name[i];
    if (i >= 160 || !(x == '_' || (x >= 'A' && x <= 'Z') ||
        (x >= 'a' && x <= 'z') || (x >= '0' && x <= '9'))) return NULL;
  }
  return name;
}

static const char *air_jvm_image_name(const HcCHashFun *fun) {
  return air_jvm_image_ident((const char *)fun->base.base.base.str);
}

static const HcCHashClass *air_jvm_image_fwd(const HcCHashClass *type) {
  for (int i = 0; type && type->fwd_class && i < 128; ++i) type = type->fwd_class;
  return type && !type->fwd_class ? type : NULL;
}

static int air_jvm_image_address(const HcCHash *symbol) {
  AirJvmImage *img = &air_jvm_image;
  if (!air_jvm_image_ident((const char *)symbol->str)) return -1;
  for (size_t i = 0; i < img->ndata; ++i)
    if (img->data[i].symbol == symbol) return (int)i;
  if (img->ndata == JVM_IMAGE_LIMIT) { img->failed = 1; return -1; }
  int id = (int)img->ndata++;
  img->data[id] = (AirJvmGlobalCapture){.symbol=symbol, .event=-1};
  return id;
}

/* This callback observes Cmp's declarations, not the native data_addr.
 * The latter can point at a relocation slot or at uninitialized padding. */
static void air_jvm_image_global(void *table, void *symbol, int64_t event, uint64_t bits) {
  AirJvmImage *img = &air_jvm_image;
  if (table != air_jvm_module.table || img->failed || !symbol) return;
  int id = air_jvm_image_address(symbol);
  if (id < 0) return;
  AirJvmGlobalCapture *g = img->data + id;
  if (event >= JVM_GLOBAL_ELEMENT) {
    // Fold only complete, contiguous aggregate initializers. A missing
    // element may be a string relocation, pointer or executable thunk.
    // Never use a partial snapshot as if it were a zero-filled object.
    AirJvmImageInit *init = img->init + id;
    uint64_t offset = (uint64_t)(event-JVM_GLOBAL_ELEMENT) / 16;
    unsigned width = (unsigned)event & 15;
    if (g->event != JVM_GLOBAL_BAD_TYPE || offset != init->bytes ||
        (width != 1 && width != 2 && width != 4 && width != 8)) return;
    if (init->count == init->cap) {
      size_t cap = init->cap ? init->cap * 2 : 8;
      if (cap <= init->cap || cap > SIZE_MAX / sizeof *init->v) { img->failed = 1; return; }
      AirJvmImageElement *v = realloc(init->v,cap*sizeof *v);
      if (!v) { img->failed = 1; return; }
      init->cap = cap;
      init->v = v;
    }
    if (width < 8) bits &= (UINT64_C(1) << (8*width)) - 1;
    init->v[init->count++] = (AirJvmImageElement){bits,width};
    init->bytes += width;
  } else if (event == JVM_GLOBAL_CONSTANT) {
    if (g->event == JVM_GLOBAL_INITIALIZER || g->event == JVM_GLOBAL_TYPED_INIT) {
      g->constant = 1;
      g->initial = bits;
    }
  } else g->event = (int)event;
}

static int air_jvm_image_data_id(unsigned index) {
  AirJvmImage *img = &air_jvm_image;
  const HcCHashGlblVar *g = (const HcCHashGlblVar *)img->data[index].symbol;
  const HcCHash *h = air_jvm_lookup_local(air_jvm_module.table,
                                          (const char *)g->base.base.str, HC_HTT_GLBL_VAR);
  if (h == &g->base.base) return (int)index;
  /* Only a typed forward extern can become an alias of its definition. */
  const HcCHashGlblVar *resolved = (const HcCHashGlblVar *)h;
  if (!resolved || !(g->flags & HC_GVF_EXTERN) || g->var_class != resolved->var_class ||
      g->size != resolved->size || ((g->flags ^ resolved->flags) & (HC_GVF_FUN | HC_GVF_ARRAY)))
    return -1;
  for (size_t i = 0; i < img->ndata; ++i)
    if (img->data[i].symbol == h) return (int)i;
  return -1;
}

static const char *air_jvm_image_data_kind(const AirJvmGlobalCapture *d) {
  const HcCHashGlblVar *g = (const HcCHashGlblVar *)d->symbol;
  if (g->flags & (HC_GVF_ALIAS | HC_GVF_FUN)) return "unsupported";
  if (d->constant && g->size > 0 && g->size <= 8) return "bits";
  if (d->event == JVM_GLOBAL_ZERO || d->event == JVM_GLOBAL_TYPED_ZERO) return "zero";
  if (g->flags & (HC_GVF_IMPORT | HC_GVF_EXTERN) || d->event == JVM_GLOBAL_BAD_TYPE)
    return "external";
  return "unsupported";
}

static void air_jvm_image_seal_data(void) {
  AirJvmImage *img = &air_jvm_image;
  for (size_t i = 0; i < img->ndata; ++i) {
    AirJvmGlobalCapture *d = img->data + i;
    const HcCHashGlblVar *g = (const HcCHashGlblVar *)d->symbol;
    if (air_jvm_image_data_id((unsigned)i) != (int)i || !g->var_class || g->size <= 0 ||
        g->var_class->ptr_stars_cnt > 4 || (g->flags & HC_GVF_FUN)) continue;
    const HcCHashClass *base = g->var_class - g->var_class->ptr_stars_cnt;
    const HcCHashClass *raw = air_jvm_image_fwd(base);
    const char *type = air_jvm_image_ident((const char *)base->base.base.str);
    if (!raw || !type) continue;
    const char *name = (const char *)d->symbol->str;
    const AirJvmImageInit *init = img->init + i;
    const char *kind = air_jvm_image_data_kind(d);
    int complete = d->event == JVM_GLOBAL_BAD_TYPE && init->bytes == (uint64_t)g->size;
    if (complete) kind = "zero";
    uint64_t bits = d->initial;
    if (g->size < 8) bits &= (UINT64_C(1) << (8*g->size)) - 1;
    fprintf(img->symbols, "data\t%s\t%s\t%u\t%lld\t%lld\t%s\t%llu\n", name, type,
            (unsigned)g->var_class->ptr_stars_cnt, (long long)raw->raw_type,
            (long long)g->size, kind, (unsigned long long)bits);
    for (const HcCArrayDim *dim = g->dim.next; dim; dim = dim->next)
      fprintf(img->symbols, "dim\t%s\t%lld\t%lld\n", name,
              (long long)dim->cnt, (long long)dim->total_cnt);
    if (complete) {
      for (size_t j = 0, pos = 0; j < init->count; ++j) {
        AirJvmImageElement e = init->v[j];
        fprintf(img->symbols, "init\t%s\t%zu\t%u\t%llu\n", name,pos,e.width,
                (unsigned long long)e.bits);
        pos += e.width;
      }
    }
    if (strcmp(kind,"unsupported")) img->available[i] = 1;
  }
}

/* The real declaration also covers definitions with no separate header:
 * those can have a native export without a typed runtime HashFind entry. */
static int air_jvm_image_type(FILE *out, const HcCHashClass *type, const HcCMemberLst *arg) {
  type = air_jvm_image_fwd(type);
  if (!type || type->ptr_stars_cnt > 4) return 0;
  const HcCHashClass *base = type - type->ptr_stars_cnt;
  const char *name = air_jvm_image_ident((const char *)base->base.base.str);
  if (!name) return 0;
  if (!out) return 1;
  fprintf(out, "\t%s:%u:%lld", name, (unsigned)type->ptr_stars_cnt, (long long)base->raw_type);
  if (arg) {
    int has_default = (arg->flags & 1) != 0;
    fprintf(out, ":%u:%d:", (unsigned)arg->flags, has_default && !arg->dft_val);
    if (has_default && !(arg->flags & HC_MLF_FUN) && !type->ptr_stars_cnt &&
        ((type->raw_type >= RT_I8i && type->raw_type <= RT_U64i) || type->raw_type == RT_F64))
      fprintf(out, "%lld", (long long)arg->dft_val);
    else fputc('-', out);
  }
  return 1;
}

static int air_jvm_image_abi(FILE *out, const HcCHashFun *fun) {
  if (out) fprintf(out, "abi\t%s\t%u\t%u\t%u\t1", air_jvm_image_name(fun),
                   fun->base.base.base.type, (unsigned)fun->base.flags, fun->arg_cnt);
  if (!air_jvm_image_type(out, fun->return_class, NULL)) return 0;
  const HcCMemberLst *arg = fun->base.member_lst_and_root;
  for (unsigned i = 0; i < fun->arg_cnt; ++i, arg = arg->next)
    if (!arg || !air_jvm_image_type(out, arg->member_class, arg))
      return 0;
  if (out) fputc('\n', out);
  return 1;
}

static void air_jvm_image_calls(const AirJvmImageNode *node) {
  AirJvmImage *img = &air_jvm_image;
  for (size_t k = 0; k < node->body.ncalls; ++k) {
    unsigned target = node->body.calls[k].index;
    size_t i = 0;
    while (i < k && node->body.calls[i].index != target) ++i;
    if (i != k) continue;
    const HcCHashFun *callee = target < JVM_IMAGE_LIMIT ? img->nodes[target].fun :
        (const HcCHashFun *)air_jvm_module.import_symbols[target - JVM_IMAGE_LIMIT];
    fprintf(img->symbols, "call\t%s\t%s\t(", air_jvm_image_name(node->fun),
            air_jvm_image_name(callee));
    const HcCMemberLst *arg = callee->base.member_lst_and_root;
    for (unsigned a = 0; a < callee->arg_cnt; ++a, arg = arg->next)
      fputc(air_jvm_import_abi(air_jvm_holyc_raw(arg->member_class), 1), img->symbols);
    fprintf(img->symbols, ")%c\n", air_jvm_import_abi(air_jvm_holyc_raw(callee->return_class), 1));
  }
}

static int air_jvm_image_id(const HcCHashFun *fun) {
  AirJvmImage *img = &air_jvm_image;
  for (size_t i = 0; i < img->count; ++i)
    if (img->nodes[i].fun == fun) return (int)i;
  if (img->count == JVM_IMAGE_LIMIT) { img->failed = 1; return -1; }
  img->nodes[img->count].fun = fun;
  return (int)img->count++;
}

static AirJvmImageNode *air_jvm_image_begin(CCmpCtrl *cc, const CLFuncInfo *info) {
  AirJvmImage *img = &air_jvm_image;
  if (!img->nodes || img->failed || !info->is_aot || !cc->backend_user_data4 ||
      (void *)(uintptr_t)cc->backend_user_data5 != air_jvm_module.table) return NULL;
  const HcCHashFun *fun = (const HcCHashFun *)(uintptr_t)cc->backend_user_data4;
  const char *name = air_jvm_image_name(fun);
  if (!name) return NULL;
  int id = air_jvm_image_id(fun);
  if (id < 0) return NULL;
  AirJvmImageNode *node = img->nodes + id;
  /* Cmp legitimately includes some files twice (StrA.HC in HCRT).
   * Follow its last definition for this symbol, then check both table
   * identity and final code offset again at seal. */
  if (node->seen) {
    air_jvm_drop_body(&node->body);
    *node = (AirJvmImageNode){.fun=fun};
  }
  node->seen = 1;
  node->entry = fun->exe_addr;
  if (air_jvm_named(name, img->excluded, img->nexcluded) >= 0)
    node->why = "environment";
  if (node->why) return NULL;
  return node;
}

/* HolyC allows an erased list cursor (T **p; p = *p). Only recognize
 * this recursive root if the AIR actually feeds a single read-only word
 * load back to the same pointer local. No second source, stores or calls. */
static int air_jvm_image_cursor(const AirFunction *f) {
  unsigned load = f->nv;
  if (f->argc != 1 || f->ncalls) return 0;
  for (unsigned i = 0; i < f->nv; ++i) {
    const AirValue *v = f->v + i;
    if (v->op == AIR_LOAD) {
      if (load != f->nv || (v->aux & ~16) != 8 || v->a >= i || f->v[v->a].op != AIR_VGET)
        return 0;
      load = i;
    } else if (v->op > AIR_VSET && v->op != AIR_ICMP && v->op != AIR_ZERO && v->op != AIR_ADD) return 0;
  }
  if (load == f->nv) return 0;
  int root = 0, back = 0;
  for (unsigned i = 0; i < f->nv; ++i) {
    const AirValue *v = f->v + i;
    if (v->op != AIR_VSET || v->imm != f->v[f->v[load].a].imm) continue;
    if (v->a >= i) return 0;
    if (f->v[v->a].op == AIR_ARG && !f->v[v->a].imm) root = 1;
    else if (v->a == load) back = 1;
    else return 0;
  }
  return root && back;
}

/* Replace resolved guest addresses, never native data slots, with calls
 * to the per-image checked symbol provider. A nonzero relocation addend
 * becomes ordinary AIR arithmetic. The generic JVM address-import ABI is
 * intentionally for native memory only and is not enabled on this path. */
static const char *air_jvm_image_lower_data(AirJvmCapture *c) {
  AirFunction *f = &c->f;
  if (!c->naddresses) return NULL;
  if (f->nv > INT_MAX/3 || f->ncalls > f->nv || c->naddresses > f->nv)
    return "oversized AIR image";
  unsigned extra = 0;
  for (size_t i = 0; i < c->naddresses; ++i) {
    AirJvmBinding b = c->addresses[i];
    const HcCHashGlblVar *g = (const HcCHashGlblVar *)air_jvm_image.data[b.index].symbol;
    if (g->size <= 0 || f->v[b.value].imm > (uint64_t)g->size)
      return "invalid guest relocation addend";
    if (f->v[b.value].imm) extra += 2;
  }
  AirCall *calls = realloc(f->calls, (f->ncalls + c->naddresses)*sizeof *calls);
  if (!calls) return "cannot allocate guest calls";
  f->calls = calls;
  f->callcap = (unsigned)(f->ncalls + c->naddresses);
  unsigned *map = calloc(f->nv+1, sizeof *map);
  AirValue *values = calloc(f->nv+extra, sizeof *values);
  if (!map || !values) {
    free(map); free(values);
    return "cannot allocate guest address values";
  }
  for (size_t i = 0; i < c->naddresses; ++i)
    map[c->addresses[i].value] = (unsigned)i + 1;
  unsigned next = 0;
  for (unsigned i = 0; i < f->nv; ++i) {
    AirValue v = f->v[i];
    if (map[i]) {
      AirJvmBinding *b = &c->addresses[map[i]-1];
      b->value = next;
      calls[f->ncalls] = (AirCall){.is_short=1};
      values[next++] = (AirValue){.op=AIR_CALL,.type=AIR_I64,.aux=(int)f->ncalls++,.line=v.line};
      if (v.imm) {
        values[next++] = (AirValue){.op=AIR_IMM,.type=AIR_I64,.imm=v.imm,.line=v.line};
        values[next] = (AirValue){.op=AIR_ADD,.type=AIR_I64,.a=next-2,.b=next-1,.line=v.line};
        ++next;
      }
    } else {
      int n = air_arity(v.op);
      if (n >= 1 || (v.op == AIR_CALL && !calls[v.aux].is_short)) v.a = map[v.a];
      if (n >= 2) v.b = map[v.b];
      if (n >= 3) v.c = map[v.c];
      values[next++] = v;
    }
    map[i] = next-1;
  }
  for (unsigned i = 0; i < f->ncall_args; ++i)
    f->call_args[i].val = map[f->call_args[i].val];
  for (unsigned i = 0; i < f->ncalls; ++i)
    if (calls[i].has_vargc_val) calls[i].vargc_val = map[calls[i].vargc_val];
  for (size_t i = 0; i < c->ncalls; ++i) c->calls[i].value = map[c->calls[i].value];
  for (size_t i = 0; i < c->nmanaged_calls; ++i) c->managed_calls[i] = map[c->managed_calls[i]];
  for (unsigned i = 0; i < f->nb; ++i) {
    AirBlock *b = f->block+i;
    b->start = b->start ? map[b->start-1]+1 : 0;
    b->end = b->end ? map[b->end-1]+1 : 0;
    if (air_exit_has_value(b->exit)) b->result = map[b->result];
  }
  free(map);
  free(f->v);
  f->v = values;
  f->nv = f->vcap = next;
  return air_valid(f) ? NULL : "invalid remapped guest address";
}

/* A word is not a pointer just because it fits the JVM carrier. Trace
 * each return back to one typed parameter or a resolved data relocation.
 * Unknown/ambiguous ownership, raw loads and local frames never qualify.
 * A virtual local can have several definitions, including a loop backedge:
 * only a common base (and optionally NULL) survives the fixed point. */
enum { JVM_NOT_BORROWED = -1, JVM_NULL = -2, JVM_UNSEEN = 0 };
static int air_jvm_join_parent(int a, int b) {
  if (!a || a == JVM_NULL) return b ? b : a;
  if (!b || b == JVM_NULL || a == b) return a;
  return JVM_NOT_BORROWED;
}

/* Cmp sometimes spills every incoming argument even for a trivial return.
 * Recover only exact entry stores of T* into a private, unaliased word.
 * Any escaping frame address, partial rewrite or second store invalidates
 * that proof. Returning the frame address itself is never permitted. */
static void air_jvm_image_spills(const AirFunction *f, int *state, const int *args) {
  if (!f->nb || !f->nv || f->argc > 127) return;
  unsigned *uses = calloc(f->nv,sizeof *uses);
  if (!uses) return;
  air_jvm_uses(f,uses);
  for (unsigned i = 0; i < f->nv; ++i) {
    const AirValue *v = f->v+i;
    if (v->op == AIR_LOAD || v->op == AIR_STORE) --uses[v->a];
  }
  for (unsigned i = 0; i < f->nv; ++i)
    if (f->v[i].op == AIR_FRAME_ADDR && uses[i]) { free(uses); return; }
  free(uses);

  unsigned budget = f->argc;
  for (unsigned i = 0; budget && i < f->block[0].end; ++i) {
    const AirValue *v = f->v+i;
    if (v->op != AIR_STORE || v->aux != 8 || f->v[v->a].op != AIR_FRAME_ADDR ||
        f->v[v->b].op != AIR_ARG || args[f->v[v->b].imm] <= 0) continue;
    --budget;
    uint64_t slot = f->v[v->a].imm;
    int unchanged = 1;
    for (unsigned j = 0; j < f->nv; ++j) {
      const AirValue *w = f->v+j;
      if (j == i || w->op != AIR_STORE || f->v[w->a].op != AIR_FRAME_ADDR) continue;
      uint64_t offset = f->v[w->a].imm;
      if (offset-slot < 8 || slot-offset < (unsigned)(w->aux & 15)) { unchanged = 0; break; }
    }
    if (!unchanged) continue;
    for (unsigned j = i+1; j < f->nv; ++j) {
      const AirValue *load = f->v+j;
      if (load->op == AIR_LOAD && (load->aux & ~16) == 8 &&
          f->v[load->a].op == AIR_FRAME_ADDR && f->v[load->a].imm == slot)
        state[j] = args[f->v[v->b].imm];
    }
  }
}

static int air_jvm_image_parents(const AirJvmCapture *c, int *parents) {
  const AirFunction *f = &c->f;
  int *state = calloc((size_t)f->nv+f->nvars+f->argc+1, sizeof *state);
  if (!state) return 0;
  int *vars = state + f->nv, *args = vars + f->nvars;
  const HcCMemberLst *arg = c->symbol->base.member_lst_and_root;
  for (unsigned i = 0; i < f->argc; ++i, arg = arg->next)
    args[i] = arg->member_class->ptr_stars_cnt == 1 ? (int)i+1 : JVM_NOT_BORROWED;
  for (size_t i = 0; i < c->naddresses; ++i)
    state[c->addresses[i].value] = (int)(f->argc+c->addresses[i].index+1);

  air_jvm_image_spills(f,state,args);
  int stable = 0;
  for (unsigned pass = 0; pass < 64 && !stable; ++pass) {
    stable = 1;
    for (unsigned i = 0; i < f->nv; ++i) {
      const AirValue *v = f->v+i;
      int p = JVM_NOT_BORROWED;
      switch (v->op) {
      case AIR_ARG: p = args[v->imm]; break;
      case AIR_IMM: if (!v->imm) p = JVM_NULL; break;
      case AIR_SHORT_ADDR: case AIR_DATA_ADDR: case AIR_LOAD:
        if (!state[i]) state[i] = JVM_NOT_BORROWED;
        continue;
      case AIR_COPY: p = state[v->a]; break;
      case AIR_VGET: p = vars[v->imm]; break;
      case AIR_VSET: {
        int prev = vars[v->imm];
        vars[v->imm] = air_jvm_join_parent(prev,state[v->a]);
        if (prev != vars[v->imm]) stable = 0;
        break;
      }
      case AIR_SELECT: p = air_jvm_join_parent(state[v->b],state[v->c]); break;
      case AIR_ADD: case AIR_SUB: {
        int a = state[v->a], b = state[v->b];
        if (!a || !b) p = JVM_UNSEEN;
        else if (a > 0 && b < 0) p = a;
        else if (a < 0 && b > 0 && v->op == AIR_ADD) p = b;
        break;
      }
      default: break;
      }
      state[i] = p;
    }
  }
  for (unsigned i = 0; stable && i < f->nb; ++i) {
    const AirBlock *b = f->block+i;
    if (b->exit != AIR_RET) continue;
    int p = state[b->result];
    if (p == JVM_UNSEEN || p == JVM_NOT_BORROWED ||
        (p == JVM_NULL && f->v[b->result].op != AIR_IMM)) stable = 0;
    parents[i] = p;
  }
  free(state);
  return stable;
}

/* Insert a guard at every pointer-returning AIR_RET, not just at the
 * outer MethodHandle. A direct AOT caller must not get an unchecked alias.
 * The guard receives the original parent address, never its current local
 * value after a pointer walk, and the complete pointee extent from Cmp. */
static const char *air_jvm_image_lower_results(AirJvmCapture *c, int *parents,
                                               unsigned width) {
  AirFunction *f = &c->f;
  unsigned count = 0;
  for (unsigned i = 0; i < f->nb; ++i)
    if (parents[i] > 0) ++count;
  if (!count) return NULL;
  if (f->nv > AIR_MAX_VALUES || count > (AIR_MAX_VALUES-f->nv)/3 ||
      f->ncall_args > UINT_MAX-3*count || f->ncalls > UINT_MAX-2*count)
    return "oversized AIR return graph";
  AirValue *values = calloc(f->nv+3*count,sizeof *values);
  AirCall *calls = calloc(f->ncalls+2*count,sizeof *calls);
  AirCallArg *args = calloc(f->ncall_args+3*count,sizeof *args);
  AirJvmBinding *bindings = calloc(c->naddresses+2*count,sizeof *bindings);
  if (!values || !calls || !args || !bindings) {
    free(values); free(calls); free(args); free(bindings);
    return "cannot lower checked borrow";
  }
  if (f->ncalls) memcpy(calls,f->calls,f->ncalls*sizeof *calls);
  if (f->ncall_args) memcpy(args,f->call_args,f->ncall_args*sizeof *args);
  if (c->naddresses) memcpy(bindings,c->addresses,c->naddresses*sizeof *bindings);
  unsigned next = 0;
  // AIR operands are local to their block. Shift the value IDs of each
  // block by the number of inserted values in earlier return blocks.
  unsigned *shift = calloc(f->nv+1,sizeof *shift);
  if (!shift) {
    free(values); free(calls); free(args); free(bindings);
    return "cannot allocate checked return map";
  }
  size_t old_addresses = c->naddresses;
  for (unsigned i = 0; i < f->nb; ++i) {
    AirBlock *b = f->block+i;
    unsigned start = b->start, delta = next-start;
    b->start = next;
    for (unsigned j = start; j < b->end; ++j) {
      AirValue v = f->v[j];
      int n = air_arity(v.op);
      if (n >= 1 || (v.op == AIR_CALL && !calls[v.aux].is_short)) v.a += delta;
      if (n >= 2) v.b += delta;
      if (n >= 3) v.c += delta;
      if (v.op == AIR_CALL) {
        AirCall *call = &calls[v.aux];
        for (unsigned k = 0; k < call->nargs; ++k)
          args[call->arg_start+k].val += delta;
        if (call->has_vargc_val) call->vargc_val += delta;
      }
      shift[j] = delta;
      values[next++] = v;
    }
    if (air_exit_has_value(b->exit)) b->result += delta;
    if (parents[i] > 0) {
      unsigned parent = (unsigned)parents[i]-1;
      if (parent < f->argc)
        values[next++] = (AirValue){.op=AIR_ARG,.type=AIR_I64,.imm=parent,.line=b->line};
      else {
        bindings[c->naddresses++] = (AirJvmBinding){next,parent-f->argc};
        calls[f->ncalls] = (AirCall){.is_short=1};
        values[next++] = (AirValue){.op=AIR_CALL,.type=AIR_I64,.aux=(int)f->ncalls++,.line=b->line};
      }
      values[next++] = (AirValue){.op=AIR_IMM,.type=AIR_I64,.imm=width,.line=b->line};
      calls[f->ncalls] = (AirCall){.is_short=1,.nargs=3,.arg_start=f->ncall_args};
      args[f->ncall_args++] = (AirCallArg){.val=b->result};
      args[f->ncall_args++] = (AirCallArg){.val=next-2};
      args[f->ncall_args++] = (AirCallArg){.val=next-1};
      bindings[c->naddresses++] = (AirJvmBinding){next,JVM_IMAGE_LIMIT};
      b->result = next;
      values[next++] = (AirValue){.op=AIR_CALL,.type=AIR_I64,.aux=(int)f->ncalls++,.line=b->line};
    }
    b->end = next;
  }
  for (size_t i = 0; i < c->ncalls; ++i) c->calls[i].value += shift[c->calls[i].value];
  for (size_t i = 0; i < old_addresses; ++i) bindings[i].value += shift[bindings[i].value];
  free(shift);
  free(f->v); free(f->calls); free(f->call_args); free(c->addresses);
  f->v = values; f->vcap = f->nv = next;
  f->calls = calls; f->callcap = f->ncalls;
  f->call_args = args; f->call_argcap = f->ncall_args;
  c->addresses = bindings;
  return air_valid(f) ? NULL : "invalid checked return graph";
}

/* A code token and an integer have the same JVM carrier. Use Cmp's
 * actual CHashFun, not the erased AIR_CALL, to keep those ABIs distinct.
 * Raw types are the existing RT_* numbers, pN is one data indirection.
 * The signature names only a checked adapter, never a guest symbol. */
static int air_jvm_image_callback(const HcCMemberLst *arg) {
  if (!arg || (arg->flags & 31) != HC_MLF_FUN || !arg->fun_ptr ||
      arg->fun_ptr->base.ptr_stars_cnt != 1) return 0;
  const HcCHashFun *fun = arg->fun_ptr-1;
  if ((fun->base.flags & 0x7f00) || fun->arg_cnt > 16) return 0;
  AirJvmCallback cb = {.arity=fun->arg_cnt};
  int64_t result = air_jvm_holyc_raw(fun->return_class);
  if (result != RT_U0 && !(result >= RT_I8i && result <= RT_U64i) && result != RT_F64)
    return 0;
  if (result == RT_U0) strcpy(cb.name, "callback_v");
  else snprintf(cb.name,sizeof cb.name,"callback_%d",(int)result);
  const HcCMemberLst *param = fun->base.member_lst_and_root;
  for (unsigned i = 0; i < fun->arg_cnt; ++i, param = param->next) {
    if (!param || (param->flags & 31) || !param->member_class) return 0;
    const HcCHashClass *type = param->member_class;
    unsigned depth = type->ptr_stars_cnt;
    if (depth > 1) return 0;
    int64_t raw = air_jvm_holyc_raw(type-depth);
    if (!(raw >= RT_I8i && raw <= RT_U64i) && raw != RT_F64) return 0;
    size_t off = strlen(cb.name);
    snprintf(cb.name+off,sizeof cb.name-off,"_%s%d",depth ? "p" : "",(int)raw);
  }
  /* Cmp's indirect call convention passes and returns raw words, even
   * for F64. ProgramLinker converts the bits to the exact Java carriers. */
  cb.descriptor[0] = '(';
  memset(cb.descriptor+1,'J',cb.arity+1);
  strcpy(cb.descriptor+cb.arity+2,")J");
  AirJvmImage *img = &air_jvm_image;
  for (unsigned i = 1; i <= img->ncallbacks; ++i)
    if (!strcmp(img->callbacks[i].name,cb.name)) return (int)i;
  if (img->ncallbacks == JVM_MODULE_LIMIT) return 0;
  img->callbacks[++img->ncallbacks] = cb;
  return (int)img->ncallbacks;
}

/* Approve only synchronous consumption of a declared callback parameter:
 * a direct invocation or forwarding to a parameter of the same type.
 * Recover unmodified entry spills, but never treat an arbitrary integer,
 * a function loaded out of guest storage or a host address as code. */
static const char *air_jvm_lower_callbacks(AirJvmImageNode *node,const int *ids) {
  AirJvmCapture *c = &node->body;
  AirFunction *f = &c->f;
  AirJvmImage *img = &air_jvm_image;
  if (c->ncalls+c->nmanaged_calls+c->naddresses != f->ncalls) return "unbound call or indirect call";
  int *state = calloc(f->nv+1,sizeof *state);
  unsigned *uses = calloc(f->nv+1,sizeof *uses);
  const char *why = "unproven synchronous callback";
  if (!state || !uses) goto done;
  air_jvm_image_spills(f,state,node->callbacks);
  air_jvm_uses(f,uses);
  for (unsigned i = 0; i < f->nv; ++i) {
    const AirValue *v = f->v+i;
    if (v->op == AIR_ARG) state[i] = node->callbacks[v->imm];
    if (v->op == AIR_COPY && state[v->a]) {
      state[i] = state[v->a];
      --uses[v->a];
    }
    if (v->op == AIR_STORE && v->aux == 8 && state[v->b] &&
        f->v[v->b].op == AIR_ARG && f->v[v->a].op == AIR_FRAME_ADDR &&
        i < f->block[0].end) {
      // Only a private prologue spill with a proven reload counts.
      for (unsigned j = i+1; j < f->nv; ++j) {
        const AirValue *load = f->v+j;
        if (load->op == AIR_LOAD && state[j] == state[v->b] &&
            f->v[load->a].imm == f->v[v->a].imm) { --uses[v->b]; break; }
      }
    }
  }
  for (size_t i = 0; i < c->ncalls; ++i) {
    AirJvmBinding b = c->calls[i];
    if (b.index >= air_jvm_module.nmethods) continue;
    const HcCHashFun *target = img->nodes[ids[b.index]].fun;
    const HcCMemberLst *param = target->base.member_lst_and_root;
    const AirCall *call = f->calls+f->v[b.value].aux;
    if (target->arg_cnt != call->nargs) goto done;
    for (unsigned j = 0; j < call->nargs; ++j, param = param->next) {
      if (!param) goto done;
      unsigned value = f->call_args[call->arg_start+j].val;
      if (!(param->flags & HC_MLF_FUN)) continue;
      if (!state[value] || state[value] != air_jvm_image_callback(param)) goto done;
      --uses[value];
    }
  }
  if (f->ncall_args > UINT_MAX-c->nmanaged_calls) goto done;
  if (c->nmanaged_calls) {
    // Repack the arguments exactly once. Token is now the leading word
    // of a static checked import, never AIR's process-wide indirect ABI.
    AirCallArg *args = calloc(f->ncall_args+c->nmanaged_calls,sizeof *args);
    if (!args) goto done;
    unsigned pos = 0;
    size_t k = 0;
    for (unsigned i = 0; i < f->nv; ++i) {
      AirValue *v = f->v+i;
      if (v->op != AIR_CALL) continue;
      AirCall *call = f->calls+v->aux;
      int indirect = k < c->nmanaged_calls && i == c->managed_calls[k];
      if (pos+call->nargs+indirect > f->ncall_args+c->nmanaged_calls) { free(args); goto done; }
      unsigned start = pos;
      if (indirect) {
        unsigned id = state[v->a];
        if (!id || call->is_short || call->is_vararg || call->has_vargc_val ||
            call->ret_f64 || call->nargs != img->callbacks[id].arity) { free(args); goto done; }
        for (unsigned j = 0; j < call->nargs; ++j)
          if (f->call_args[call->arg_start+j].is_f64) { free(args); goto done; }
        args[pos++] = (AirCallArg){.val=v->a};
        --uses[v->a];
        call->is_short = 1;
        v->a = 0;
        c->addresses[c->naddresses++] = (AirJvmBinding){i,JVM_IMAGE_LIMIT+id};
        ++k;
      }
      for (unsigned j = 0; j < call->nargs; ++j) args[pos++] = f->call_args[call->arg_start+j];
      call->arg_start = start;
      call->nargs += indirect;
    }
    free(f->call_args);
    f->call_args = args;
    f->call_argcap = f->ncall_args = pos;
  }
  for (unsigned i = 0; i < f->nv; ++i) if (state[i] && uses[i]) goto done;
  why = air_valid(f) ? NULL : "invalid checked callback lowering";
done:
  free(state); free(uses);
  return why;
}

static void air_jvm_image_capture(AirJvmImageNode *node, const CLFuncInfo *info,
                                  const AirFunction *f, const DataItem *data, unsigned ndata) {
  AirJvmModuleCapture *m = &air_jvm_module;
  AirJvmCapture *c = &node->body;
  AirJvmRequest req = {.module_methods="image", .checked_memory=1, .image=1};
  const HcCHashFun *fun = node->fun;
  const char *name = air_jvm_image_name(fun);
  /* Temporary call indices for this routine only. Resolve by the compiler's
   * symbol identity, never by spellings found in comments, macros or locals. */
  int ids[JVM_MODULE_LIMIT];
  m->nmethods = 0;
  for (unsigned i = 0; i < ndata; ++i) {
    const DataItem *d = data + i;
    if (!d->misc || (d->kind != DK_SHORT && d->kind != DK_RELOC)) continue;
    const HcCHash *h = (const HcCHash *)(uintptr_t)CL_MiscHi(d->misc);
    if (!h || !(h->type & HC_HTT_FUN) || !air_jvm_bucket_has(m->table, h)) continue;
    const HcCHashFun *dest = (const HcCHashFun *)h;
    const char *label = air_jvm_image_name(dest);
    if (!label) continue;
    int slot = air_jvm_named(label, m->methods, m->nmethods);
    if (slot >= 0) {
      if (air_jvm_image.nodes[ids[slot]].fun != dest) node->why = "ambiguous binding";
      continue;
    }
    fprintf(air_jvm_image.report, "ref\t%s\t%s\n", name, label);
    if (h->type & HC_HTF_IMPORT ||
        air_jvm_named(label, m->import_names, m->nimports) >= 0) continue;
    if (m->nmethods == JVM_MODULE_LIMIT) { node->why = "too many references"; break; }
    int id = air_jvm_image_id(dest);
    if (id < 0) return;
    ids[m->nmethods] = id;
    m->methods[m->nmethods++] = label;
  }
  if (!node->why) node->why = air_jvm_check_holyc(&req, fun, info, f);
  if (!node->why && !air_jvm_image_abi(NULL, fun)) node->why = "unknown HolyC type";
  if (node->why) return;
  const HcCMemberLst *arg = fun->base.member_lst_and_root;
  int callbacks = 0;
  for (unsigned i = 0; i < f->argc; ++i, arg = arg->next) {
    if (arg->flags & HC_MLF_FUN) {
      if (f->argc > 16 || !(node->callbacks[i] = air_jvm_image_callback(arg)) ||
          air_jvm_holyc_raw(fun->return_class) == RT_PTR) {
        node->why = "unsupported callback ABI"; return;
      }
      callbacks = 1;
    }
    if (arg->member_class->ptr_stars_cnt == 2) {
      if (!air_jvm_image_cursor(f)) { node->why = "unproven pointer cursor"; return; }
      node->checked = 2;
    } else if (arg->member_class->ptr_stars_cnt) node->checked = 1;
  }
  if (!air_jvm_clone_function(&c->f, f)) node->why = "unsupported AIR body";
  else if (!air_jvm_module_bind(c, data, ndata, callbacks)) node->why = "cannot bind symbols";
  else if (c->nblobs || c->nglobals) node->why = "needs guest data";
  else if (c->ncalls+c->nmanaged_calls != c->f.ncalls) node->why = "unbound call or indirect call";
  /* A void function with only private-frame spills and no calls has no
   * observable implementation (including Cmp's prologues for empty bodies).
   * Never present it as a working API merely because it compiled. */
  if (!node->why && !c->ncalls && !c->nmanaged_calls && air_jvm_holyc_raw(fun->return_class) == RT_U0 &&
      !air_jvm_local_frame_only(&(AirJvmMethod){.function=&c->f}))
    node->why = "void body has no observable effect";
  if (node->why) return;
  // CIR has already materialized the typed argc/argv pair as two
  // ordinary words. Adapt this clone only, leaving native code unchanged.
  if (c->f.is_vararg) {
    if (air_jvm_holyc_raw(fun->return_class) == RT_PTR) {
      node->why = "variadic result may escape temporary argv storage"; return;
    }
    c->f.is_vararg = 0;
  }
  c->symbol = fun;
  if (air_jvm_holyc_raw(fun->return_class) == RT_PTR) {
    const HcCHashClass *result = fun->return_class;
    if (result->ptr_stars_cnt != 1 || node->checked == 2 ||
        result[-1].size <= 0 || result[-1].size > 65536) {
      node->why = "unknown guest pointer result type"; return;
    }
    node->checked = 1;
    int *parents = calloc(f->nb+1,sizeof *parents);
    if (!parents || !air_jvm_image_parents(c,parents)) node->why = "unproven guest pointer result";
    if (!node->why) node->why = air_jvm_image_lower_data(c);
    if (!node->why) node->why = air_jvm_image_lower_results(c,parents,(unsigned)result[-1].size);
    free(parents);
  } else node->why = air_jvm_image_lower_data(c);
  if (!node->why && callbacks) node->why = air_jvm_lower_callbacks(node,ids);
  if (node->why) return;
  for (size_t i = 0; i < c->ncalls; ++i) {
    unsigned local = c->calls[i].index;
    c->calls[i].index = local < m->nmethods ? (unsigned)ids[local] :
                       (unsigned)(JVM_IMAGE_LIMIT + local - m->nmethods);
  }
}

/* Build each rooted subgraph using the ordinary AIR module emitter. The
 * original capture stays immutable except for the idempotent F64 adaptation.
 * Group-local method indices are assigned only after the closure is known. */
static int air_jvm_image_emit(unsigned root) {
  AirJvmImage *img = &air_jvm_image;
  AirJvmModuleCapture *m = &air_jvm_module;
  unsigned ids[JVM_MODULE_LIMIT] = {root};
  unsigned imports[JVM_MODULE_LIMIT];
  unsigned globals[JVM_MODULE_LIMIT];
  char names[JVM_MODULE_LIMIT][168];
  unsigned callbacks[JVM_MODULE_LIMIT];
  size_t nc = 0;
  AirJvmImport linked[3*JVM_MODULE_LIMIT+1];
  size_t n = 1, ni = 0, ng = 0;
  int pointer_dependency = 0, guard = 0;
  int checked = img->nodes[root].checked;
  const char *name = air_jvm_image_name(img->nodes[root].fun);
  const char *why = NULL, *bad = NULL;
  for (size_t i = 0; !why && i < n; ++i) {
    AirJvmImageNode *node = img->nodes + ids[i];
    AirJvmCapture *c = &node->body;
    bad = air_jvm_image_name(node->fun);
    if (node->why) why = node->why;
    else if (!c->symbol) why = "no captured definition";
    else if (air_jvm_lookup_local(m->table, bad, HC_HTT_FUN) != &node->fun->base.base.base ||
             node->entry != node->fun->exe_addr)
      why = "rebound method";
    else if (node->checked) pointer_dependency = 1;
    for (size_t k = 0; !why && k < c->naddresses; ++k) {
      if (c->addresses[k].index > JVM_IMAGE_LIMIT) {
        unsigned id = c->addresses[k].index - JVM_IMAGE_LIMIT;
        size_t p = 0;
        while (p < nc && callbacks[p] != id) ++p;
        if (p == nc) callbacks[nc++] = id;
        continue;
      }
      if (c->addresses[k].index == JVM_IMAGE_LIMIT) { guard = 1; continue; }
      int index = air_jvm_image_data_id(c->addresses[k].index);
      if (index < 0 || !img->available[index]) { why = "missing or rebound guest global"; break; }
      c->addresses[k].index = (unsigned)index;
      size_t p = 0;
      while (p < ng && globals[p] != (unsigned)index) ++p;
      if (p == ng) {
        if (ng == JVM_MODULE_LIMIT) why = "too many guest globals";
        else globals[ng++] = (unsigned)index;
      }
    }
    for (size_t k = 0; !why && k < c->ncalls; ++k) {
      unsigned target = c->calls[k].index;
      if (target >= JVM_IMAGE_LIMIT) {
        unsigned idx = target - JVM_IMAGE_LIMIT;
        const HcCHash *h = m->import_symbols[idx];
        const HcCHashFun *fun = air_jvm_import_decl(h);
        if (!fun || air_jvm_lookup_local(m->table, m->import_names[idx], HC_HTT_FUN) != h ||
            !air_jvm_import_signature(fun, m->imports[idx].descriptor, 0))
          why = "incompatible host import";
        else {
          size_t p = 0;
          while (p < ni && imports[p] != idx) ++p;
          if (p == ni) { imports[ni] = idx; linked[ni++] = m->imports[idx]; }
        }
      } else {
        size_t p = 0;
        while (p < n && ids[p] != target) ++p;
        if (p == n) {
          if (n == JVM_MODULE_LIMIT) why = "closure too large";
          else ids[n++] = target;
        }
      }
    }
  }
  if (!why && ng && checked == 2) why = "pointer cursor also uses guest globals";
  if (ng) checked = 1;
  if (!why && pointer_dependency && !checked) why = "pointer dependency without storage";
  for (size_t i = 0; !why && checked && i < ni; ++i)
    if (strcmp(linked[i].class_name, "java/lang/Math")) why = "checked body requires pure imports";
  for (size_t i = 0; !why && i < ng; ++i) {
    snprintf(names[i],sizeof names[i],"global_%s",img->data[globals[i]].symbol->str);
    linked[ni+i] = (AirJvmImport){"aiwnios/runtime/HcrtSymbols", names[i], "()J", 0};
  }
  if (!why && guard)
    linked[ni+ng] = (AirJvmImport){"aiwnios/runtime/LiveDataMemory$Checked","borrowResult","(JJJ)J",0};
  for (size_t i = 0; !why && i < nc; ++i) {
    const AirJvmCallback *cb = img->callbacks+callbacks[i];
    linked[ni+ng+guard+i] = (AirJvmImport){"aiwnios/runtime/HcrtSymbols",cb->name,cb->descriptor,0};
  }
  AirJvmMethod methods[JVM_MODULE_LIMIT] = {{0}};
  AirMachineCode code = {0};
  AirCompileError diagnostic = {0};
  if (!why) {
    m->nmethods = n;
    for (size_t i = 0; i < n; ++i) m->body[i].symbol = img->nodes[ids[i]].fun;
    for (size_t i = 0; !why && i < n; ++i) {
      AirJvmCapture c = img->nodes[ids[i]].body;
      bad = air_jvm_image_name(c.symbol);
      size_t count = c.ncalls + c.naddresses;
      c.calls = count ? calloc(count,sizeof *c.calls) : NULL;
      if (count && !c.calls) { img->failed = 1; why = "allocation failure"; break; }
      if (c.ncalls) memcpy(c.calls,img->nodes[ids[i]].body.calls,c.ncalls*sizeof *c.calls);
      for (size_t k = 0; k < c.ncalls; ++k) {
        unsigned target = c.calls[k].index;
        if (target >= JVM_IMAGE_LIMIT) c.calls[k].index = (unsigned)n + target - JVM_IMAGE_LIMIT;
        else for (unsigned p = 0; p < n; ++p) if (ids[p] == target) { c.calls[k].index = p; break; }
      }
      why = air_jvm_link_f64(m, &c);
      for (size_t k = 0; k < c.ncalls; ++k) {
        unsigned target = c.calls[k].index;
        if (target >= n) for (unsigned p = 0; p < ni; ++p)
          if (imports[p] == target - n) { c.calls[k].index = (unsigned)n + p; break; }
      }
      for (size_t k = 0; k < c.naddresses; ++k) {
        unsigned p = 0;
        if (c.addresses[k].index > JVM_IMAGE_LIMIT) {
          while (p < nc && callbacks[p] != c.addresses[k].index-JVM_IMAGE_LIMIT) ++p;
          p += (unsigned)ng + guard;
        } else while (p < ng && globals[p] != c.addresses[k].index) ++p;
        c.calls[c.ncalls++] = (AirJvmBinding){c.addresses[k].value, (unsigned)(n+ni+p)};
      }
      methods[i] = (AirJvmMethod){.name=bad, .function=&img->nodes[ids[i]].body.f,
          .calls=c.calls, .ncalls=c.ncalls,
          .returns_void=air_jvm_holyc_raw(c.symbol->return_class)==RT_U0};
      if (!why && !checked) why = air_jvm_local_frame_only(&methods[i]);
    }
  }
  char owner[192], file[4096];
  snprintf(owner, sizeof owner, "HcrtAuto_%s", name);
  if (!why) {
    bad = NULL;
    int ok = checked ?
      air_compile_jvm_module_checked(owner,methods,n,linked,ni+ng+guard+nc,"aiwnios/runtime/LiveDataMemory$Checked",
                                     &code,&diagnostic) :
      air_compile_jvm_module_linked(owner,methods,n,NULL,0,NULL,0,linked,ni,1,&code,&diagnostic);
    if (!ok) why = diagnostic.message ? diagnostic.message : "cannot emit class";
  }
  if (!why && (snprintf(file,sizeof file,"%s/%s.class",img->dir,owner) >= (int)sizeof file ||
               air_jvm_write(file,&code))) img->failed = 1;
  if (why) fprintf(img->report,"skip\t%s\t%s\t%s\n",name,bad ? bad : "-",why);
  else {
    air_jvm_image_abi(img->symbols, img->nodes[root].fun);
    air_jvm_image_calls(img->nodes + root);
    for (unsigned i = 0; i < 16; ++i) if (img->nodes[root].callbacks[i])
      fprintf(img->symbols,"callback\t%s\t%u\t%s\n",name,i,
              img->callbacks[img->nodes[root].callbacks[i]].name);
    for (size_t i = 0; i < ng; ++i)
      fprintf(img->symbols, "use\t%s\t%s\n", name, img->data[globals[i]].symbol->str);
    fprintf(img->report,"emit\t%s\t%d\t",name,checked);
    for (size_t i = n; i > 0; --i) fprintf(img->report,"%s%s",methods[i-1].name,i==1?"":",");
    fprintf(img->report,"\t");
    for (size_t i = 0; i < ni; ++i) fprintf(img->report,"%s%s",i?",":"",m->import_names[imports[i]]);
    fprintf(img->report,"\n");
  }
  for (size_t i = 0; i < n; ++i) free((void *)methods[i].calls);
  free(code.bytes);
  return !why;
}

static int64_t air_jvm_image_scope(void *table, int64_t op) {
  AirJvmImage *img = &air_jvm_image;
  AirJvmModuleCapture *m = &air_jvm_module;
  if (!op) {
    if (!table || m->table || !AiwnIsBootstrapBuild()) return 0;
    m->table = table;
    m->image_address = air_jvm_image_address;
    img->dir = getenv("AIWN_AIR_JVM_IMAGE");
    const char *excluded = getenv("AIWN_AIR_JVM_EXCLUDE");
    char path[4096];
    int ok = 1;
    if (!img->dir || !excluded || !(img->excludes = strdup(excluded)) ||
        snprintf(path,sizeof path,"%s/image.tsv",img->dir) >= (int)sizeof path ||
        !(img->report = fopen(path,"wx")) ||
        snprintf(path,sizeof path,"%s/symbols.tsv",img->dir) >= (int)sizeof path ||
        !(img->symbols = fopen(path,"wx")) ||
        !(img->init = calloc(JVM_IMAGE_LIMIT,sizeof *img->init)) ||
        !(img->data = calloc(JVM_IMAGE_LIMIT,sizeof *img->data)) ||
        !(img->nodes = calloc(JVM_IMAGE_LIMIT,sizeof *img->nodes)) ||
        air_jvm_read_imports(m,air_jvm_config()->module_imports,0)) img->failed = 1;
    if (!img->failed) {
      img->nexcluded = air_jvm_split(img->excludes,img->excluded,1,&ok);
      if (!ok) img->failed = 1;
      fprintf(img->symbols,"AIWNIOS-AIR-SYMBOLS-1\n");
      fprintf(img->report,"AIWNIOS-AIR-IMAGE-1\n");
    }
    return 1;
  }
  if (m->table != table) return 1;
  size_t emitted = 0, seen = 0;
  if (op==1 && !img->failed) air_jvm_image_seal_data();
  for (size_t i = 0; op==1 && !img->failed && i < img->count; ++i)
    if (img->nodes[i].seen) { ++seen; emitted += air_jvm_image_emit((unsigned)i); }
  if (img->symbols) {
    if (op==1 && !img->failed) fprintf(img->symbols,"end\n");
    if (ferror(img->symbols)) img->failed = 1;
    if (fclose(img->symbols)) img->failed = 1;
  }
  if (img->report) {
    if (op==1 && !img->failed) fprintf(img->report,"end\t%zu\t%zu\n",seen,emitted);
    if (ferror(img->report)) img->failed = 1;
    if (fclose(img->report)) img->failed = 1;
  }
  int ok = !img->failed && op == 1;
  if (!ok) fprintf(stderr,"air-jvm: incomplete AOT image, discard generated files\n");
  else fprintf(stderr,"air-jvm: Cmp captured %zu bodies and emitted %zu classes\n",seen,emitted);
  for (size_t i = 0; i < img->count; ++i) air_jvm_drop_body(&img->nodes[i].body);
  for (size_t i = 0; i < img->ndata; ++i) free(img->init[i].v);
  free(img->init); free(img->data); free(img->nodes); free(img->excludes);
  *img = (AirJvmImage){0};
  air_jvm_module_drop();
  return ok;
}

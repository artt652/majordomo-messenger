/* One thread: pages in WebView have no shared memory. */
#include "snt_par.h"
int snt_par_threads(void) { return 1; }
void snt_par_for(long n, long chunk, snt_par_fn fn, void *ctx) { (void)chunk; fn(ctx, 0, n); }

/*
 * CAD Lite conversion engine: a thin wrapper around LibreDWG (GPL-3.0), compiled to WebAssembly.
 *   cl_dwg2dxf(in, out) : DWG -> DXF (keeps the drawing's version)
 *   cl_dxf2dwg(in, out) : DXF -> DWG (AutoCAD 2000 format, the version LibreDWG writes reliably)
 * Returns LibreDWG error flags; values >= 128 (DWG_ERR_CRITICAL) mean failure.
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <dwg.h>
#include "common.h"
#include "bits.h"
#include "out_dxf.h"
#ifdef __EMSCRIPTEN__
#include <emscripten/emscripten.h>
#define API EMSCRIPTEN_KEEPALIVE
#else
#define API
#endif

API int cl_dwg2dxf (const char *in, const char *out)
{
  Dwg_Data dwg;
  Bit_Chain dat = { 0 };
  int err;
  memset (&dwg, 0, sizeof (Dwg_Data));
  err = dwg_read_file (in, &dwg);
  if (err >= DWG_ERR_CRITICAL)
    {
      dwg_free (&dwg);
      return err;
    }
  dat.version = dwg.header.version;
  dat.from_version = dwg.header.from_version;
  dat.fh = fopen (out, "wb");
  if (!dat.fh)
    {
      dwg_free (&dwg);
      return DWG_ERR_IOERROR;
    }
  err |= dwg_write_dxf (&dat, &dwg);
  fclose (dat.fh);
  dwg_free (&dwg);
  return err;
}

API int cl_dxf2dwg (const char *in, const char *out)
{
  Dwg_Data dwg;
  int err;
  memset (&dwg, 0, sizeof (Dwg_Data));
  dwg.header.version = R_2000;
  err = dxf_read_file (in, &dwg);
  if (err >= DWG_ERR_CRITICAL)
    {
      dwg_free (&dwg);
      return err;
    }
  dwg.header.version = R_2000;
  if (dwg.header.from_version == R_INVALID)
    dwg.header.from_version = dwg.header.version;
  err |= dwg_write_file (out, &dwg);
  dwg_free (&dwg);
  return err;
}

#ifdef CL_NATIVE_TEST
int main (int argc, char **argv)
{
  if (argc != 4) { fprintf (stderr, "usage: %s dwg2dxf|dxf2dwg in out\n", argv[0]); return 2; }
  int r = strcmp (argv[1], "dwg2dxf") == 0 ? cl_dwg2dxf (argv[2], argv[3]) : cl_dxf2dwg (argv[2], argv[3]);
  printf ("result 0x%x\n", r);
  return r >= DWG_ERR_CRITICAL;
}
#endif

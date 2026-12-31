import { newReleases } from "@/lib/server/recs";

export async function GET() {
  try {
    return Response.json(await newReleases(), { headers: { "cache-control": "public, max-age=1800" } });
  } catch (e) {
    return Response.json({ error: (e as Error).message }, { status: 502 });
  }
}

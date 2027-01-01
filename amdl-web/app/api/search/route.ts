import { NextResponse } from 'next/server';
import { generateDeveloperToken } from '@/lib/apple-music';

export const dynamic = 'force-dynamic';

export async function GET(request: Request) {
  const { searchParams } = new URL(request.url);
  const query = searchParams.get('term');

  if (!query) {
    return NextResponse.json({ error: 'Missing search term' }, { status: 400 });
  }

  try {
    const developerToken = generateDeveloperToken();

    const response = await fetch(
      `https://api.music.apple.com/v1/catalog/us/search?term=${encodeURIComponent(query)}&types=songs,albums&limit=5`,
      {
        headers: {
          Authorization: `Bearer ${developerToken}`,
        },
      }
    );

    const data = await response.json();
    return NextResponse.json(data);
  } catch (err: any) {
    return NextResponse.json({ error: err.message }, { status: 500 });
  }
}
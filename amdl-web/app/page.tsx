/** @type {import('next').Metadata} */
export const metadata = {
  title: 'AMDL Web - Apple Music Playback',
  description: 'Standalone web app for Apple Music playback using AMDL/amp-api',
};

'client'

import { useState } from 'react';

export default function Home() {
  const [searchTerm, setSearchTerm] = useState('');
  const [results, setResults] = useState<any>(null);
  const [loading, setLoading] = useState(false);

  const handleSearch = async (e: React.FormEvent) => {
    e.preventDefault();
    setLoading(true);
    try {
      const res = await fetch(`/api/search?term=${encodeURIComponent(searchTerm)}`);
      const data = await res.json();
      setResults(data);
    } catch (err) {
      console.error(err);
    } finally {
      setLoading(false);
    }
  };

  return (
    <main className="p-8 max-w-xl mx-auto">
      <h1 className="text-2xl font-bold mb-4">Apple Music AMDL Web Player</h1>
      <form onSubmit={handleSearch} className="flex gap-2 mb-6">
        <input
          type="text"
          value={searchTerm}
          onChange={(e) => setSearchTerm(e.target.value)}
          placeholder="Search songs, artists..."
          className="border p-2 rounded flex-1 text-black"
        />
        <button type="submit" className="bg-black text-white px-4 py-2 rounded">
          {loading ? 'Searching...' : 'Search'}
        </button>
      </form>

      {results && results.results?.songs && (
        <div>
          <h2 className="text-xl font-semibold mb-2">Songs</h2>
          <ul className="space-y-2">
            {results.results.songs.data.map((song: any) => (
              <li key={song.id} className="border p-3 rounded flex justify-between items-center">
                <div>
                  <p className="font-bold">{song.attributes.name}</p>
                  <p className="text-sm text-gray-600">{song.attributes.artistName}</p>
                </div>
              </li>
            ))}
          </ul>
        </div>
      )}
    </main>
  );
}
/**
 * Apple Music Developer Token Generator
 * 
 * Generates a JWT bearer token for Apple Music API access.
 * Requires environment variables:
 * - APPLE_TEAM_ID: Your Apple Developer Team ID
 * - APPLE_KEY_ID: Your Apple Developer Key ID
 * - APPLE_PRIVATE_KEY: Your Apple Developer .p8 private key (with \n preserved)
 */
import jwt from 'jsonwebtoken';

export function generateDeveloperToken(): string {
  const teamId = process.env.APPLE_TEAM_ID;
  const keyId = process.env.APPLE_KEY_ID;
  let privateKey = process.env.APPLE_PRIVATE_KEY;

  if (!teamId || !keyId || !privateKey) {
    throw new Error('Missing Apple Music credentials in environment variables.');
  }

  // Ensure privateKey has proper newlines
  privateKey = privateKey.replace(/\\n/g, '\n');

  const token = jwt.sign({}, privateKey, {
    algorithm: 'ES256',
    expiresIn: '20m',
    issuer: teamId,
    header: {
      alg: 'ES256',
      kid: keyId,
    },
  });

  return token;
}
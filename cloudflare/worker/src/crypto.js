// Webhook 签名校验与 GitHub App JWT。

const encoder = new TextEncoder();

function base64url(bytes) {
    let binary = '';
    for (const byte of new Uint8Array(bytes)) binary += String.fromCharCode(byte);
    return btoa(binary).replaceAll('+', '-').replaceAll('/', '_').replaceAll('=', '');
}

export async function verifySignature(secret, body, header) {
    const match = /^sha256=([0-9a-f]{64})$/u.exec(header || '');
    if (!match || !secret) return false;
    const key = await crypto.subtle.importKey('raw', encoder.encode(secret),
        { name: 'HMAC', hash: 'SHA-256' }, false, ['verify']);
    const signature = Uint8Array.from(match[1].match(/../gu), (pair) => Number.parseInt(pair, 16));
    return crypto.subtle.verify('HMAC', key, signature, body);
}

function der(tag, content) {
    const length = content.length;
    const size = length < 0x80 ? [length]
        : length < 0x100 ? [0x81, length]
            : [0x82, length >> 8, length & 0xff];
    return Uint8Array.from([tag, ...size, ...content]);
}

/** GitHub 下载的是 PKCS#1，WebCrypto 只接受 PKCS#8；在内存中补上外层结构。 */
export function pkcs8FromPem(pem) {
    const match = /-----BEGIN (RSA )?PRIVATE KEY-----([A-Za-z0-9+/=\s]+)-----END (?:RSA )?PRIVATE KEY-----/u.exec(pem || '');
    if (!match) throw new Error('GITHUB_APP_PRIVATE_KEY is not a PEM private key');
    const bytes = Uint8Array.from(atob(match[2].replace(/\s/gu, '')), (char) => char.charCodeAt(0));
    if (!match[1]) return bytes;
    const algorithm = [0x30, 0x0d, 0x06, 0x09, 0x2a, 0x86, 0x48, 0x86, 0xf7, 0x0d, 0x01, 0x01, 0x01, 0x05, 0x00];
    return der(0x30, [0x02, 0x01, 0x00, ...algorithm, ...der(0x04, bytes)]);
}

export async function appJwt(clientId, pem, now = Date.now()) {
    const key = await crypto.subtle.importKey('pkcs8', pkcs8FromPem(pem),
        { name: 'RSASSA-PKCS1-v1_5', hash: 'SHA-256' }, false, ['sign']);
    const seconds = Math.floor(now / 1000);
    const part = (value) => base64url(encoder.encode(JSON.stringify(value)));
    const unsigned = `${part({ alg: 'RS256', typ: 'JWT' })}.${part({ iat: seconds - 60, exp: seconds + 540, iss: clientId })}`;
    return `${unsigned}.${base64url(await crypto.subtle.sign('RSASSA-PKCS1-v1_5', key, encoder.encode(unsigned)))}`;
}

const http = require('node:http');
const { createHash, randomUUID } = require('node:crypto');

const port = Number(process.env.WORKBUDDY_PROBE_PORT || 18982);
const origin = `http://127.0.0.1:${port}`;
const clientId = 'workbuddy-local-probe';
const redirects = new Set();
const codes = new Map();
const tokens = new Map();

async function readBody(request) {
  const chunks = [];
  let size = 0;
  for await (const chunk of request) {
    size += chunk.length;
    if (size > 16384) throw new Error('Request body too large');
    chunks.push(chunk);
  }
  return Buffer.concat(chunks).toString('utf8');
}

http.createServer(async (request, response) => {
  const { pathname, searchParams } = new URL(request.url, origin);
  response.setHeader('Cache-Control', 'no-store');
  const sendJson = (body) => {
    response.setHeader('Content-Type', 'application/json');
    response.end(JSON.stringify(body));
  };
  const badRequest = (error) => {
    response.statusCode = 400;
    return sendJson({ error });
  };

  switch (pathname) {
    case '/mcp':
      if (tokens.get(request.headers.authorization) > Date.now()) {
        let message;
        try {
          message = JSON.parse(await readBody(request));
        } catch {
          return badRequest('invalid_request');
        }
        if (message?.id == null) {
          response.statusCode = 202;
          return response.end();
        }
        const reply = { jsonrpc: '2.0', id: message.id };
        switch (message.method) {
          case 'initialize':
            console.log('Authenticated MCP initialization received');
            return sendJson({ ...reply, result: {
              protocolVersion: message.params?.protocolVersion || '2025-03-26',
              capabilities: { tools: {} },
              serverInfo: { name: 'engineering-oauth-probe', version: '1.0.0' }
            } });
          case 'tools/list':
            console.log('Authenticated MCP tools/list received');
            return sendJson({ ...reply, result: { tools: [] } });
          case 'ping':
            return sendJson({ ...reply, result: {} });
          default:
            return sendJson({ ...reply, error: { code: -32601, message: 'Method not found' } });
        }
      }
      console.log('MCP request received');
      response.statusCode = 401;
      response.setHeader('WWW-Authenticate',
        `Bearer resource_metadata="${origin}/.well-known/oauth-protected-resource/mcp"`);
      return response.end();
    case '/.well-known/oauth-protected-resource/mcp':
    case '/.well-known/oauth-protected-resource':
      console.log('Protected resource metadata requested');
      return sendJson({ resource: `${origin}/mcp`, authorization_servers: [origin] });
    case '/.well-known/oauth-authorization-server':
      console.log('Authorization server metadata requested');
      return sendJson({
        issuer: origin,
        authorization_endpoint: `${origin}/authorize`,
        token_endpoint: `${origin}/token`,
        registration_endpoint: `${origin}/register`,
        response_types_supported: ['code'],
        grant_types_supported: ['authorization_code'],
        token_endpoint_auth_methods_supported: ['none'],
        code_challenge_methods_supported: ['S256']
      });
    case '/register': {
      if (request.method !== 'POST') break;
      console.log('OAuth client registration requested');
      let metadata;
      try {
        metadata = JSON.parse(await readBody(request));
      } catch {
        response.statusCode = 400;
        return sendJson({ error: 'invalid_client_metadata' });
      }
      const redirectUris = metadata?.redirect_uris;
      if (!Array.isArray(redirectUris) || redirectUris.length === 0 ||
          !redirectUris.every(uri => typeof uri === 'string' && uri.startsWith('workbuddy://'))) {
        response.statusCode = 400;
        return sendJson({ error: 'invalid_redirect_uri' });
      }
      redirectUris.forEach(uri => redirects.add(uri));
      response.statusCode = 201;
      return sendJson({
        client_id: clientId,
        redirect_uris: redirectUris,
        token_endpoint_auth_method: 'none',
        grant_types: ['authorization_code'],
        response_types: ['code']
      });
    }
    case '/authorize': {
      const redirect = searchParams.get('redirect_uri');
      const challenge = searchParams.get('code_challenge');
      const state = searchParams.get('state');
      const invalidParameters = [
        [searchParams.get('client_id') === clientId, 'client_id'],
        [redirects.has(redirect), 'redirect_uri (register again after restarting the probe)'],
        [searchParams.get('response_type') === 'code', 'response_type'],
        [Boolean(state), 'state'],
        [searchParams.get('code_challenge_method') === 'S256', 'code_challenge_method'],
        [/^[\w-]{43}$/.test(challenge || ''), 'code_challenge']
      ].filter(([valid]) => !valid).map(([, parameter]) => parameter);
      if (invalidParameters.length > 0) {
        console.warn('Authorization request rejected:', invalidParameters.join(', '));
        return badRequest('invalid_request');
      }
      console.log('Browser authorization endpoint reached');
      const code = randomUUID();
      codes.set(code, { redirect, challenge, expires: Date.now() + 120000 });
      const callback = new URL(redirect);
      callback.searchParams.set('code', code);
      callback.searchParams.set('state', state);
      response.setHeader('Content-Type', 'text/plain; charset=utf-8');
      response.statusCode = 302;
      response.setHeader('Location', callback.href);
      return response.end('Returning to WorkBuddy with a test authorization code.');
    }
    case '/token': {
      if (request.method !== 'POST') break;
      let form;
      try {
        form = new URLSearchParams(await readBody(request));
      } catch {
        return badRequest('invalid_request');
      }
      const code = form.get('code');
      const grant = codes.get(code);
      const verifier = form.get('code_verifier') || '';
      if (form.get('grant_type') !== 'authorization_code') return badRequest('unsupported_grant_type');
      if (!grant || grant.expires <= Date.now() || form.get('client_id') !== clientId ||
          form.get('redirect_uri') !== grant.redirect || !/^[A-Za-z0-9._~-]{43,128}$/.test(verifier) ||
          createHash('sha256').update(verifier).digest('base64url') !== grant.challenge) {
        return badRequest('invalid_grant');
      }
      codes.delete(code);
      const token = randomUUID();
      tokens.set(`Bearer ${token}`, Date.now() + 300000);
      console.log('Authorization code exchanged (PKCE verified)');
      return sendJson({ access_token: token, token_type: 'Bearer', expires_in: 300 });
    }
  }

  response.statusCode = 404;
  response.end();
}).listen(port, '127.0.0.1', () => console.log(`OAuth probe listening at ${origin}/mcp`));

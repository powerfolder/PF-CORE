/*
 * Copyright 2004 - 2024 Christian Sprajc. All rights reserved.
 * Copyright 2024 - 2026 EINBERG UG (haftungsbeschränkt). All rights reserved.
 *
 * This file is part of PowerFolder.
 *
 * PowerFolder is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation.
 *
 * PowerFolder is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with PowerFolder. If not, see <http://www.gnu.org/licenses/>.
 *
 */
package de.dal33t.powerfolder.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

public class OAuth2ClientTest {

    private static final String REDIRECTS = "[\"https://claude.ai/api/mcp/auth_callback\"]";

    @Test
    public void testNewClient() {
        OAuth2Client client = OAuth2Client.newClient("Claude", REDIRECTS, OAuth2Client.SCOPE_MCP);

        assertNotNull(client.getId());
        assertEquals("Claude", client.getClientName());
        assertEquals(REDIRECTS, client.getRedirectURIs());
        assertEquals(OAuth2Client.SCOPE_MCP, client.getScope());
        assertEquals(OAuth2Client.AUTH_METHOD_NONE, client.getTokenEndpointAuthMethod());
        assertTrue(client.isPublicClient());
        assertNotNull(client.getCreated());
        assertNull(client.getLastUsed());
    }

    @Test
    public void testClientIdsAreUnique() {
        OAuth2Client one = OAuth2Client.newClient("Claude", REDIRECTS, OAuth2Client.SCOPE_MCP);
        OAuth2Client two = OAuth2Client.newClient("Claude", REDIRECTS, OAuth2Client.SCOPE_MCP);

        assertNotEquals(one.getId(), two.getId());
    }

    @Test
    public void testTouchSetsLastUsed() {
        OAuth2Client client = OAuth2Client.newClient("Claude", REDIRECTS, OAuth2Client.SCOPE_MCP);

        assertNull(client.getLastUsed());

        client.touch();

        assertNotNull(client.getLastUsed());
    }

    @Test
    public void testRedirectURIsMandatory() {
        try {
            OAuth2Client.newClient("Claude", null, OAuth2Client.SCOPE_MCP);
            fail("Client without redirect URIs must not be created");
        } catch (Exception e) {
        }

        try {
            OAuth2Client.newClient("Claude", "   ", OAuth2Client.SCOPE_MCP);
            fail("Client with blank redirect URIs must not be created");
        } catch (Exception e) {
        }
    }

    @Test
    public void testRedirectURIListKeepsOnlyNonBlankStrings() {
        OAuth2Client client = OAuth2Client.newClient("Claude",
            "[\"https://a.example.com/cb\", 42, null, {\"uri\": \"https://x.example.com\"}, \"\", \"   \", true, "
                + "[\"https://nested.example.com\"], \"https://b.example.com/cb\"]", OAuth2Client.SCOPE_MCP);

        assertEquals(Arrays.asList("https://a.example.com/cb", "https://b.example.com/cb"), client.getRedirectURIList());
    }

    @Test
    public void testRedirectURIListOfUnreadableValueIsEmpty() throws Exception {
        String[] unreadable = {"not json", "[\"https://a.example.com/cb\"", "{\"redirect_uris\": []}",
            "\"https://a.example.com/cb\"", "42", "[]", "[null, 1, \" \"]", "", "   ", null};
        for (String stored : unreadable) {
            OAuth2Client client = OAuth2Client.newClient("Claude", REDIRECTS, OAuth2Client.SCOPE_MCP);
            setRedirectURIs(client, stored);

            List<String> uris = client.getRedirectURIList();
            assertNotNull(uris, "Stored value: " + stored);
            assertTrue(uris.isEmpty(), "Stored value: " + stored);
        }
    }

    @Test
    public void testRedirectURIListReadsJacksonWrittenValue() throws Exception {
        List<String> uris = Arrays.asList("https://claude.ai/api/mcp/auth_callback", "http://127.0.0.1:33418/callback",
            "https://example.com/cb?a=1&b=</script>");
        String stored = new ObjectMapper().writeValueAsString(uris);
        OAuth2Client client = OAuth2Client.newClient("Claude", stored, OAuth2Client.SCOPE_MCP);

        assertEquals(uris, client.getRedirectURIList());
    }

    @Test
    public void testEncodeRedirectURIsRoundTrip() {
        List<String> uris = Arrays.asList("https://claude.ai/api/mcp/auth_callback", "https://example.com/</script>",
            "http://localhost:8080/cb?x=\"y\"");
        String encoded = OAuth2Client.encodeRedirectURIs(uris);
        OAuth2Client client = OAuth2Client.newClient("Claude", encoded, OAuth2Client.SCOPE_MCP);

        assertEquals(encoded, client.getRedirectURIs());
        assertEquals(uris, client.getRedirectURIList());

        assertEquals("[]", OAuth2Client.encodeRedirectURIs(Collections.emptyList()));
        assertThrows(NullPointerException.class, () -> OAuth2Client.encodeRedirectURIs(null));
    }

    private static void setRedirectURIs(OAuth2Client client, String redirectURIs) throws Exception {
        Field field = OAuth2Client.class.getDeclaredField(OAuth2Client.PROPERTYNAME_REDIRECT_URIS);
        field.setAccessible(true);
        field.set(client, redirectURIs);
    }
}

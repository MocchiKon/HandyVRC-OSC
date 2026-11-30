package org.example.oscquery;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * Reads the OSC address space that another OSCQuery service (VRChat) serves over HTTP.
 * <p>
 * Used for validating the configured avatar parameters, for reading the values VRChat does not send over OSC on its
 * own (SPS 3 needs them) and for finding where VRChat receives OSC messages. Every problem is handled gracefully: the
 * returned list is simply empty (or the address null) when the service cannot be read.
 */
@Slf4j
public class OscQueryTreeClient
{
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final String AVATAR_PARAMETERS_PATH = "/avatar/parameters";
    private static final String HOST_INFO_QUERY = "HOST_INFO";
    private static final int HTTP_OK = 200;
    private static final int MAX_PORT = 65_535;

    private final HttpClient httpClient;
    private final Duration timeout;

    public OscQueryTreeClient(Duration timeout)
    {
        this.timeout = timeout;
        this.httpClient = HttpClient.newBuilder().connectTimeout(timeout).build();
    }

    /**
     * Fetches all avatar parameters of the given service, trying all of its addresses and finally loopback
     * (VRChat on Windows only serves its OSCQuery tree to applications on the same machine).
     *
     * @return all parameters of the avatar that is currently loaded, or an empty list when they cannot be read
     */
    public List<OscQueryNode> fetchAvatarParameters(OscQueryServiceProfile profile)
    {
        for (InetAddress address : addressesToTry(profile))
        {
            try
            {
                List<OscQueryNode> parameters = fetchAvatarParameters(address, profile.port());
                if (!parameters.isEmpty())
                {
                    return parameters;
                }
            }
            catch (IOException e)
            {
                log.debug("Could not read OSCQuery tree of {} at {}: {}", profile.name(),
                        address.getHostAddress(), e.getMessage());
            }
            catch (InterruptedException e)
            {
                Thread.currentThread().interrupt();
                return List.of();
            }
        }
        return List.of();
    }

    List<OscQueryNode> fetchAvatarParameters(InetAddress address, int port) throws IOException, InterruptedException
    {
        return parseAvatarParameters(fetchJson(address, port, null));
    }

    /**
     * Reads where the given service (VRChat) receives OSC messages from its {@code HOST_INFO}, trying all of its
     * addresses and finally loopback, like {@link #fetchAvatarParameters(OscQueryServiceProfile)}.
     *
     * @return the address and UDP port OSC messages for the service are sent to, or null when they cannot be read
     */
    public InetSocketAddress fetchOscInput(OscQueryServiceProfile profile)
    {
        for (InetAddress address : addressesToTry(profile))
        {
            try
            {
                InetSocketAddress oscInput = parseOscInput(fetchJson(address, profile.port(), HOST_INFO_QUERY), address);
                if (oscInput != null)
                {
                    return oscInput;
                }
            }
            catch (IOException e)
            {
                log.debug("Could not read HOST_INFO of {} at {}: {}", profile.name(), address.getHostAddress(),
                        e.getMessage());
            }
            catch (InterruptedException e)
            {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return null;
    }

    /**
     * Reads the OSC input of a service from its {@code HOST_INFO}. The address it names is not always usable as it
     * is: a service that listens on all interfaces names the wildcard address, and VRChat on another device (a
     * Quest) names its own loopback address. The address the service answered at is used instead then.
     *
     * @param hostInfo     the {@code HOST_INFO} the service served
     * @param answeredFrom the address the service answered at
     * @return the address and UDP port to send OSC messages to, or null when {@code HOST_INFO} names no valid port
     */
    static InetSocketAddress parseOscInput(JsonNode hostInfo, InetAddress answeredFrom)
    {
        JsonNode portNode = hostInfo == null ? null : hostInfo.get("OSC_PORT");
        if (portNode == null || !portNode.canConvertToInt() || portNode.asInt() <= 0 || portNode.asInt() > MAX_PORT)
        {
            return null;
        }
        String ip = hostInfo.hasNonNull("OSC_IP") ? hostInfo.get("OSC_IP").asText().trim() : "";
        InetAddress address = answeredFrom;
        if (!ip.isEmpty())
        {
            try
            {
                InetAddress named = InetAddress.getByName(ip);
                boolean unusable = named.isAnyLocalAddress() || named.isLoopbackAddress() && !isOwnAddress(answeredFrom);
                address = unusable ? answeredFrom : named;
            }
            catch (UnknownHostException e)
            {
                log.debug("HOST_INFO names the OSC address '{}', which does not resolve: {}", ip, e.getMessage());
            }
        }
        return new InetSocketAddress(address, portNode.asInt());
    }

    /** @return whether the address belongs to this computer */
    private static boolean isOwnAddress(InetAddress address)
    {
        if (address.isLoopbackAddress() || address.isAnyLocalAddress())
        {
            return true;
        }
        try
        {
            return NetworkInterface.getByInetAddress(address) != null;
        }
        catch (SocketException e)
        {
            return false;
        }
    }

    /**
     * @param query the query of the request ({@code HOST_INFO}), or null for the whole tree
     */
    private JsonNode fetchJson(InetAddress address, int port, String query) throws IOException, InterruptedException
    {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(uri(address, port, query))
                .timeout(timeout)
                .header("Accept", "application/json")
                .GET()
                .build();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != HTTP_OK)
        {
            throw new IOException("OSCQuery service answered with status " + response.statusCode());
        }
        return OBJECT_MAPPER.readTree(response.body());
    }

    /**
     * Walks an OSCQuery tree and collects every leaf below {@code /avatar/parameters}, which are the avatar
     * parameters VRChat currently exposes.
     */
    static List<OscQueryNode> parseAvatarParameters(JsonNode root)
    {
        List<OscQueryNode> parameters = new ArrayList<>();
        collectParameters(root, "/", parameters);
        return parameters;
    }

    private static void collectParameters(JsonNode node, String nodePath, List<OscQueryNode> parameters)
    {
        if (node == null || !node.isObject())
        {
            return;
        }
        String path = node.hasNonNull("FULL_PATH") ? node.get("FULL_PATH").asText() : nodePath;
        JsonNode contents = node.get("CONTENTS");
        if (contents == null || !contents.isObject() || contents.isEmpty())
        {
            // A node without children is an OSC method (a concrete parameter)
            if (path.startsWith(AVATAR_PARAMETERS_PATH + "/"))
            {
                parameters.add(new OscQueryNode(path,
                        node.hasNonNull("TYPE") ? node.get("TYPE").asText() : null,
                        node.hasNonNull("ACCESS") ? node.get("ACCESS").asInt() : null,
                        firstValue(node.get("VALUE"))));
            }
            return;
        }
        contents.fields().forEachRemaining(entry ->
                collectParameters(entry.getValue(), childPath(path, entry.getKey()), parameters));
    }

    /**
     * @return the first entry of the VALUE array of a node (OSCQuery lists one value per OSC argument) as a number,
     * or null when there is none or it is not a number
     */
    private static Float firstValue(JsonNode values)
    {
        JsonNode value = values != null && values.isArray() && !values.isEmpty() ? values.get(0) : values;
        if (value == null)
        {
            return null;
        }
        if (value.isNumber())
        {
            return value.floatValue();
        }
        if (value.isBoolean())
        {
            return value.booleanValue() ? 1f : 0f;
        }
        return null;
    }

    private static String childPath(String parentPath, String childName)
    {
        return parentPath.endsWith("/") ? parentPath + childName : parentPath + "/" + childName;
    }

    private static List<InetAddress> addressesToTry(OscQueryServiceProfile profile)
    {
        // A service may advertise an address it does not actually listen on, loopback is the fallback
        LinkedHashSet<InetAddress> addresses = new LinkedHashSet<>(profile.addresses());
        try
        {
            addresses.add(InetAddress.getByName("127.0.0.1"));
        }
        catch (UnknownHostException e)
        {
            log.debug("127.0.0.1 does not resolve: {}", e.getMessage());
        }
        return List.copyOf(addresses);
    }

    private static URI uri(InetAddress address, int port, String query) throws IOException
    {
        try
        {
            return new URI("http", null, address.getHostAddress(), port, "/", query, null);
        }
        catch (URISyntaxException e)
        {
            throw new IOException("Invalid OSCQuery service address " + address.getHostAddress(), e);
        }
    }
}

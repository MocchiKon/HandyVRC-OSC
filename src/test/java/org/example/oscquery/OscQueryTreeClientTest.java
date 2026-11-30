package org.example.oscquery;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class OscQueryTreeClientTest
{
    /** Trimmed down version of the tree VRChat serves over OSCQuery. */
    private static final String VRCHAT_TREE = """
            {
              "FULL_PATH": "/",
              "ACCESS": 0,
              "CONTENTS": {
                "avatar": {
                  "FULL_PATH": "/avatar",
                  "ACCESS": 0,
                  "CONTENTS": {
                    "change": {"FULL_PATH": "/avatar/change", "TYPE": "s", "ACCESS": 1, "VALUE": [""]},
                    "parameters": {
                      "FULL_PATH": "/avatar/parameters",
                      "ACCESS": 0,
                      "CONTENTS": {
                        "MuteSelf": {"FULL_PATH": "/avatar/parameters/MuteSelf", "TYPE": "T", "ACCESS": 3, "VALUE": [false]},
                        "OGB": {
                          "FULL_PATH": "/avatar/parameters/OGB",
                          "ACCESS": 0,
                          "CONTENTS": {
                            "Orf": {
                              "FULL_PATH": "/avatar/parameters/OGB/Orf",
                              "ACCESS": 0,
                              "CONTENTS": {
                                "Blowjob": {
                                  "FULL_PATH": "/avatar/parameters/OGB/Orf/Blowjob",
                                  "ACCESS": 0,
                                  "CONTENTS": {
                                    "PenOthersNewRoot": {"FULL_PATH": "/avatar/parameters/OGB/Orf/Blowjob/PenOthersNewRoot", "TYPE": "f", "ACCESS": 1},
                                    "PenOthersNewTip": {"FULL_PATH": "/avatar/parameters/OGB/Orf/Blowjob/PenOthersNewTip", "TYPE": "f", "ACCESS": 1}
                                  }
                                }
                              }
                            }
                          }
                        }
                      }
                    }
                  }
                },
                "tracking": {"FULL_PATH": "/tracking", "ACCESS": 0, "CONTENTS": {
                  "vrsystem": {"FULL_PATH": "/tracking/vrsystem", "ACCESS": 0}
                }}
              }
            }
            """;

    /** What VRChat answers to {@code /?HOST_INFO}. */
    private static final String VRCHAT_HOST_INFO = """
            {"NAME": "VRChat-Client-Test", "EXTENSIONS": {"ACCESS": true, "CLIPMODE": false, "RANGE": true,
             "TYPE": true, "VALUE": true}, "OSC_IP": "127.0.0.1", "OSC_PORT": 9000, "OSC_TRANSPORT": "UDP"}
            """;

    private HttpServer httpServer;
    private int port;

    @BeforeEach
    void setUp() throws IOException
    {
        httpServer = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        port = httpServer.getAddress().getPort();
        httpServer.createContext("/", exchange ->
        {
            boolean hostInfo = "HOST_INFO".equals(exchange.getRequestURI().getQuery());
            byte[] body = (hostInfo ? VRCHAT_HOST_INFO : VRCHAT_TREE).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody())
            {
                out.write(body);
            }
        });
        httpServer.start();
    }

    @AfterEach
    void tearDown()
    {
        httpServer.stop(0);
    }

    @Test
    void readsAvatarParametersFromAService() throws Exception
    {
        var client = new OscQueryTreeClient(Duration.ofSeconds(2));

        List<OscQueryNode> parameters = client.fetchAvatarParameters(InetAddress.getLoopbackAddress(), port);

        assertThat(parameters).extracting(OscQueryNode::path).containsExactlyInAnyOrder(
                "/avatar/parameters/MuteSelf",
                "/avatar/parameters/OGB/Orf/Blowjob/PenOthersNewRoot",
                "/avatar/parameters/OGB/Orf/Blowjob/PenOthersNewTip");
        assertThat(parameters)
                .filteredOn(node -> node.path().endsWith("PenOthersNewRoot"))
                .singleElement()
                .satisfies(node ->
                {
                    assertThat(node.type()).isEqualTo("f");
                    assertThat(node.access()).isEqualTo(1);
                });
    }

    @Test
    void readsTheCurrentValuesOfParameters() throws IOException
    {
        JsonNode tree = new ObjectMapper().readTree("""
                {"FULL_PATH": "/", "CONTENTS": {"avatar": {"CONTENTS": {"parameters": {"CONTENTS": {
                  "Length": {"FULL_PATH": "/avatar/parameters/OGB/Plug/Big Plug/LengthMult2", "TYPE": "f", "ACCESS": 3, "VALUE": [18.5]},
                  "Count": {"FULL_PATH": "/avatar/parameters/Count", "TYPE": "i", "ACCESS": 3, "VALUE": [3]},
                  "On": {"FULL_PATH": "/avatar/parameters/On", "TYPE": "T", "ACCESS": 3, "VALUE": [true]},
                  "Off": {"FULL_PATH": "/avatar/parameters/Off", "TYPE": "F", "ACCESS": 3, "VALUE": [false]},
                  "Text": {"FULL_PATH": "/avatar/parameters/Text", "TYPE": "s", "ACCESS": 1, "VALUE": ["text"]},
                  "Empty": {"FULL_PATH": "/avatar/parameters/Empty", "TYPE": "f", "ACCESS": 1, "VALUE": []},
                  "Unknown": {"FULL_PATH": "/avatar/parameters/Unknown", "TYPE": "f", "ACCESS": 1}}}}}}}
                """);

        assertThat(OscQueryTreeClient.parseAvatarParameters(tree))
                .extracting(OscQueryNode::path, OscQueryNode::value)
                .containsExactlyInAnyOrder(
                        org.assertj.core.groups.Tuple.tuple("/avatar/parameters/OGB/Plug/Big Plug/LengthMult2", 18.5f),
                        org.assertj.core.groups.Tuple.tuple("/avatar/parameters/Count", 3f),
                        org.assertj.core.groups.Tuple.tuple("/avatar/parameters/On", 1f),
                        org.assertj.core.groups.Tuple.tuple("/avatar/parameters/Off", 0f),
                        org.assertj.core.groups.Tuple.tuple("/avatar/parameters/Text", null),
                        org.assertj.core.groups.Tuple.tuple("/avatar/parameters/Empty", null),
                        org.assertj.core.groups.Tuple.tuple("/avatar/parameters/Unknown", null));
    }

    @Test
    void parsesParametersWithoutFullPathFromTheirParentNode() throws IOException
    {
        JsonNode tree = new ObjectMapper().readTree("""
                {"FULL_PATH": "/", "CONTENTS": {"avatar": {"CONTENTS": {"parameters": {"CONTENTS": {
                  "MyParam": {"TYPE": "f", "ACCESS": 3}}}}}}}
                """);

        assertThat(OscQueryTreeClient.parseAvatarParameters(tree))
                .extracting(OscQueryNode::path)
                .containsExactly("/avatar/parameters/MyParam");
    }

    @Test
    void ignoresEverythingOutsideOfAvatarParameters() throws IOException
    {
        JsonNode tree = new ObjectMapper().readTree(VRCHAT_TREE);

        assertThat(OscQueryTreeClient.parseAvatarParameters(tree))
                .extracting(OscQueryNode::path)
                .allMatch(path -> path.startsWith("/avatar/parameters/"));
    }

    @Test
    void returnsNoParametersWhenTheServiceCannotBeReached()
    {
        var client = new OscQueryTreeClient(Duration.ofMillis(500));
        var unreachable = new OscQueryServiceProfile("VRChat-Client-Test",
                List.of(InetAddress.getLoopbackAddress()), 1); // port 1 is never an OSCQuery service

        assertThat(client.fetchAvatarParameters(unreachable)).isEmpty();
    }

    @Test
    void readsWhereTheServiceReceivesOscMessagesFromItsHostInfo()
    {
        var client = new OscQueryTreeClient(Duration.ofSeconds(2));
        var vrchat = new OscQueryServiceProfile("VRChat-Client-Test", List.of(InetAddress.getLoopbackAddress()), port);

        assertThat(client.fetchOscInput(vrchat)).isEqualTo(new InetSocketAddress("127.0.0.1", 9000));
    }

    @Test
    void readsNoOscInputWhenTheServiceCannotBeReached()
    {
        var client = new OscQueryTreeClient(Duration.ofMillis(500));
        var unreachable = new OscQueryServiceProfile("VRChat-Client-Test",
                List.of(InetAddress.getLoopbackAddress()), 1);

        assertThat(client.fetchOscInput(unreachable)).isNull();
    }

    @Test
    void usesTheOscAddressTheHostInfoNames() throws Exception
    {
        assertThat(OscQueryTreeClient.parseOscInput(hostInfo("\"192.168.1.50\"", "9002"), loopback()))
                .isEqualTo(new InetSocketAddress("192.168.1.50", 9002));
        assertThat(OscQueryTreeClient.parseOscInput(hostInfo("\"127.0.0.1\"", "9000"), loopback()))
                .isEqualTo(new InetSocketAddress("127.0.0.1", 9000));
    }

    @Test
    void usesTheAddressTheServiceAnsweredAtWhenTheHostInfoNamesNoUsableOne() throws Exception
    {
        InetAddress quest = InetAddress.getByName("192.0.2.10"); // Never an address of this computer

        assertThat(OscQueryTreeClient.parseOscInput(hostInfo("\"0.0.0.0\"", "9000"), quest))
                .as("wildcard address").isEqualTo(new InetSocketAddress(quest, 9000));
        assertThat(OscQueryTreeClient.parseOscInput(hostInfo("\"\"", "9000"), quest))
                .as("empty address").isEqualTo(new InetSocketAddress(quest, 9000));
        assertThat(OscQueryTreeClient.parseOscInput(hostInfo(null, "9000"), quest))
                .as("no address").isEqualTo(new InetSocketAddress(quest, 9000));
        assertThat(OscQueryTreeClient.parseOscInput(hostInfo("\"127.0.0.1\"", "9000"), quest))
                .as("loopback of another device").isEqualTo(new InetSocketAddress(quest, 9000));
    }

    @Test
    void readsNoOscInputFromAHostInfoWithoutAValidPort() throws Exception
    {
        assertThat(OscQueryTreeClient.parseOscInput(hostInfo("\"127.0.0.1\"", null), loopback())).isNull();
        assertThat(OscQueryTreeClient.parseOscInput(hostInfo("\"127.0.0.1\"", "0"), loopback())).isNull();
        assertThat(OscQueryTreeClient.parseOscInput(hostInfo("\"127.0.0.1\"", "70000"), loopback())).isNull();
        assertThat(OscQueryTreeClient.parseOscInput(hostInfo("\"127.0.0.1\"", "\"port\""), loopback())).isNull();
    }

    /** @param ip and port as JSON values, null to leave them out */
    private static JsonNode hostInfo(String ip, String port) throws IOException
    {
        StringBuilder json = new StringBuilder("{\"NAME\": \"VRChat-Client-Test\", \"OSC_TRANSPORT\": \"UDP\"");
        if (ip != null)
        {
            json.append(", \"OSC_IP\": ").append(ip);
        }
        if (port != null)
        {
            json.append(", \"OSC_PORT\": ").append(port);
        }
        return new ObjectMapper().readTree(json.append('}').toString());
    }

    private static InetAddress loopback() throws IOException
    {
        return InetAddress.getByName("127.0.0.1");
    }
}

package io.descoped.rawdata.provider.gcs;

import io.descoped.rawdata.provider.avro.AvroStore;
import io.descoped.rawdata.provider.gcs.test.FakeGcs;
import io.descoped.rawdata.tck.avro.AvroStoreContractTest;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GcsStoreContractTest extends AvroStoreContractTest {

    @Override
    protected AvroStore createStore() {
        return new GcsAvroStore(new GcsClient(FakeGcs.endpoint(), GcsCredentials.NONE), FakeGcs.BUCKET, "store/");
    }

    @Override
    protected AvroStore createMissingStore() {
        return new GcsAvroStore(new GcsClient(FakeGcs.endpoint(), GcsCredentials.NONE), "no-such-bucket", "store/");
    }

    /**
     * An opened segment reads the generation it was opened on: once the object is replaced (only by hand, the engine
     * never replaces a segment), its reads fail instead of mixing two objects. The start that open read comes from
     * the opened object, the rest is read from its generation, which is gone.
     *
     * @throws IOException if GCS fails
     */
    @Test
    void anOpenedSegmentIsPinnedToItsGeneration() throws IOException {
        GcsClient client = new GcsClient(FakeGcs.endpoint(), GcsCredentials.NONE);
        byte[] content = new byte[GcsAvroStore.START + 3];
        Arrays.fill(content, (byte) 1);
        assertTrue(store.create(topic, 0, content));
        AvroStore.Segment opened = store.open(topic, 0).orElseThrow();
        assertEquals(content.length, opened.size());
        assertArrayEquals(Arrays.copyOfRange(content, GcsAvroStore.START - 2, GcsAvroStore.START + 3),
                opened.read(GcsAvroStore.START - 2, 5), "across the start: its kept bytes, then the rest");
        String name = "store/" + topic + "/segments/0000000000000000000.avro";
        long generation = client.generation(FakeGcs.BUCKET, name).orElseThrow();
        byte[] other = new byte[content.length];
        Arrays.fill(other, (byte) 9);
        assertTrue(client.upload(FakeGcs.BUCKET, name, "avro/binary", other, generation, false));
        assertArrayEquals(new byte[]{1, 1}, opened.read(1, 2), "the start that open read is the opened object's");
        assertThrows(IOException.class, () -> opened.read(GcsAvroStore.START, 3), "beyond it, the replaced object is gone");
    }
}

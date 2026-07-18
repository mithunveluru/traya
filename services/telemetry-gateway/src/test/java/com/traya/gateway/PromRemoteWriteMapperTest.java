package com.traya.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.traya.gateway.promrw.proto.RemoteWriteProto.Label;
import com.traya.gateway.promrw.proto.RemoteWriteProto.Sample;
import com.traya.gateway.promrw.proto.RemoteWriteProto.TimeSeries;
import com.traya.gateway.promrw.proto.RemoteWriteProto.WriteRequest;
import com.traya.telemetry.SignalType;
import org.junit.jupiter.api.Test;

class PromRemoteWriteMapperTest {

    private static TimeSeries.Builder series(String name, String job) {
        TimeSeries.Builder builder = TimeSeries.newBuilder();
        if (name != null) {
            builder.addLabels(Label.newBuilder().setName("__name__").setValue(name));
        }
        if (job != null) {
            builder.addLabels(Label.newBuilder().setName("job").setValue(job));
        }
        return builder;
    }

    @Test
    void mapsSamplesToMetricSignals() {
        var request = WriteRequest.newBuilder()
                .addTimeseries(series("up", "checkout")
                        .addLabels(Label.newBuilder().setName("instance").setValue("host-1"))
                        .addSamples(Sample.newBuilder().setValue(1.0).setTimestamp(1_737_045_600_000L)))
                .build();

        var signals = PromRemoteWriteController.toSignals(request, "acme");

        assertThat(signals).hasSize(1);
        var signal = signals.get(0);
        assertThat(signal.type()).isEqualTo(SignalType.METRIC);
        assertThat(signal.name()).isEqualTo("up");
        assertThat(signal.serviceName()).isEqualTo("checkout");
        assertThat(signal.timestampUnixNano()).isEqualTo(1_737_045_600_000_000_000L);
        assertThat(signal.attributes()).containsEntry("instance", "host-1");
    }

    @Test
    void skipsStalenessMarkers() {
        var request = WriteRequest.newBuilder()
                .addTimeseries(series("up", "checkout")
                        .addSamples(Sample.newBuilder().setValue(Double.NaN).setTimestamp(1_737_045_600_000L)))
                .build();

        assertThat(PromRemoteWriteController.toSignals(request, "acme")).isEmpty();
    }

    @Test
    void rejectsSeriesWithoutRequiredLabels() {
        var request = WriteRequest.newBuilder()
                .addTimeseries(series("up", null)
                        .addSamples(Sample.newBuilder().setValue(1.0).setTimestamp(1_737_045_600_000L)))
                .build();

        assertThatThrownBy(() -> PromRemoteWriteController.toSignals(request, "acme"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}

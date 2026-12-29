package enterfind.server.service;

import enterfind.server.scan.treatment.BuiltInModelDownload;

/** A model that is already here unless a test says otherwise, and never touches the network. */
class FakeModelDownload extends BuiltInModelDownload {

    State state = State.DOWNLOADED;
    int starts;

    @Override
    public DownloadStatus status() {
        return new DownloadStatus(state, switch (state) {
            case FAILED -> "no network";
            case UNSUPPORTED -> "glibc is too old";
            default -> null;
        });
    }

    @Override
    public void start() {
        starts++;
        if (state == State.MISSING || state == State.FAILED) {
            state = State.DOWNLOADING;
        }
    }
}

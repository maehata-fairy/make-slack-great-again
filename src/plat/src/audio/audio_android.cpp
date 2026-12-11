#include "audio/audio_internal.h"
#include "plat/plat.h"

namespace plat::audio {

namespace {

class UnavailablePlayer final : public Player {
public:
    explicit UnavailablePlayer(App &app) : _app(app) {}
    void load(const std::string &) override {
        _app.post([this] {
            if (onFailed)
                onFailed({Error::Unavailable, {}});
        });
    }
    void    play() override {}
    void    pause() override {}
    void    seek(int64_t) override {}
    void    stop() override {}
    int64_t positionMs() const override { return 0; }
    int64_t durationMs() const override { return 0; }

private:
    App &_app;
};

class UnavailableRecorder final : public Recorder {
public:
    explicit UnavailableRecorder(App &app) : _app(app) {}
    void start() override {
        _app.post([this] {
            if (onFailed)
                onFailed({Error::Unavailable, {}});
        });
    }
    void stop() override {}
    void cancel() override {}
    bool isRecording() const override { return false; }

private:
    App &_app;
};

} // namespace

std::unique_ptr<Player> Player::create(App &app) {
    return std::make_unique<UnavailablePlayer>(app);
}

bool canPlayExtension(std::string_view) {
    return false;
}

std::unique_ptr<Recorder> createNativeRecorder(App &app) {
    return std::make_unique<UnavailableRecorder>(app);
}

std::vector<SystemSound> systemSounds() {
    return {};
}

void playSound(const std::string &, const std::string &) {}

} // namespace plat::audio

"""Tests des utilitaires."""

from downloader_win.utils import (
    category_for,
    filename_from_url,
    human_eta,
    human_size,
    parse_content_disposition,
    sanitize_filename,
    unique_path,
)


def test_sanitize_filename():
    assert sanitize_filename("mon fichier.txt") == "mon fichier.txt"
    assert sanitize_filename('a<b>c:d"e/f\\g|h*i?j') == "a_b_c_d_e_f_g_h_i_j"
    assert sanitize_filename("...") == "telechargement"
    assert sanitize_filename("CON") == "_CON"
    assert sanitize_filename("nul.txt") == "_nul.txt"
    assert sanitize_filename("") == "telechargement"


def test_sanitize_long_name():
    name = "x" * 500 + ".exe"
    out = sanitize_filename(name)
    assert len(out) <= 200
    assert out.endswith(".exe")


def test_filename_from_url():
    assert filename_from_url("https://a.com/dir/file.mp4") == "file.mp4"
    assert filename_from_url("https://a.com/dir/") == "telechargement"
    assert filename_from_url("https://a.com/my%20file.zip") == "my file.zip"


def test_parse_content_disposition():
    assert (parse_content_disposition(
        'attachment; filename="report.pdf"') == "report.pdf")
    assert (parse_content_disposition(
        "attachment; filename=movie.mkv") == "movie.mkv")
    assert (parse_content_disposition(
        "attachment; filename*=UTF-8''caf%C3%A9.pdf") == "café.pdf")
    assert parse_content_disposition(None) is None
    assert parse_content_disposition("inline") is None


def test_category_for():
    assert category_for("a.mp4") == "video"
    assert category_for("a.MP3") == "audio"
    assert category_for("a.zip") == "archive"
    assert category_for("a.pdf") == "document"
    assert category_for("a.exe") == "program"
    assert category_for("a.blah") == "other"
    assert category_for("noext") == "other"


def test_unique_path(tmp_path):
    p1 = unique_path(str(tmp_path), "f.zip")
    assert p1.endswith("f.zip")
    (tmp_path / "f.zip").write_text("x")
    p2 = unique_path(str(tmp_path), "f.zip")
    assert p2.endswith("f (1).zip")
    (tmp_path / "f (1).zip").write_text("x")
    p3 = unique_path(str(tmp_path), "f.zip")
    assert p3.endswith("f (2).zip")


def test_human_format():
    assert human_size(0) == "0 o"
    assert human_size(2048) == "2.0 Ko"
    assert human_size(1024 ** 3) == "1.0 Go"
    assert human_size(None) == "—"
    assert human_eta(30) == "30 s"
    assert human_eta(90) == "1 min"
    assert human_eta(None) == "—"

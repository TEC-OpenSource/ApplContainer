const copy = document.querySelector('#copy-id');
if (copy) {
    const id = document.querySelector('#request-id');
    const label = copy.querySelector('span');
    let reset;
    copy.hidden = false;
    copy.addEventListener('click', async () => {
        try {
            await navigator.clipboard.writeText(id.textContent);
            label.textContent = '복사됨';
        } catch {
            const range = document.createRange();
            range.selectNodeContents(id);
            const selection = window.getSelection();
            selection.removeAllRanges();
            selection.addRange(range);
            label.textContent = '선택됨 · 직접 복사';
        }
        clearTimeout(reset);
        reset = setTimeout(() => label.textContent = '복사', 2500);
    });
}

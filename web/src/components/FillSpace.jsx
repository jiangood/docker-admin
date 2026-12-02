import React from 'react'

/** 可用空间不足时的保底高度：窗口很矮时也不至于只剩一条缝 */
const DEFAULT_MIN_HEIGHT = 360

/**
 * FillSpace —— 填满父级滚动容器的剩余区域（fill the remaining space）：宽度 100%，高度 = 容器可视区的剩余高度。
 * <p>
 * 内容比剩余空间短时正好撑满（不留空白），比剩余空间长时自然增高、由页面统一滚动，
 * 不会产生内层滚动条。需要像素尺寸的子组件（LogView / xterm / CodeMirror / canvas）
 * 用渲染函数拿 {height, width}；只做布局容器，不是页面骨架，一个页面 / 页签里只放一个。
 * <p>
 * 用法：
 * <pre>
 * &lt;FillSpace minHeight={360}&gt;
 *     &lt;ContainerFiles .../&gt;
 * &lt;/FillSpace&gt;
 *
 * &lt;FillSpace minHeight={360}&gt;
 *     {({height}) =&gt; &lt;ContainerLogs height={height}/&gt;}
 * &lt;/FillSpace&gt;
 * </pre>
 * <p>
 * TODO 上游 open-admin 提供同名组件后删除本文件并改 import
 */
export default class FillSpace extends React.Component {

    state = {
        height: this.props.minHeight || DEFAULT_MIN_HEIGHT,
        width: 0,
    }

    el = React.createRef()

    /** 父级滚动容器 / 自身尺寸变化的观察器 */
    observer = null

    componentDidMount() {
        this.measure()
        window.addEventListener('resize', this.measure)
        if (typeof ResizeObserver !== 'undefined' && this.el.current) {
            this.observer = new ResizeObserver(this.measure)
            const container = this.scrollParent()
            if (container) {
                // border-box：页面出现 / 消失竖向滚动条时容器的外框尺寸不变，不会触发，避免测量环路
                this.observer.observe(container, {box: 'border-box'})
            }
            // 自身：捕捉竖向滚动条出现、侧栏收起等只影响宽度、不会引起父级重渲染的变化
            this.observer.observe(this.el.current)
        }
    }

    componentDidUpdate() {
        // 父级数据刷新、头部卡片变高、页签条换行之后按新布局再量一次；
        // 差值不足 1px 时不会 setState，因此这里不会形成循环。
        this.measure()
    }

    componentWillUnmount() {
        window.removeEventListener('resize', this.measure)
        if (this.observer) {
            this.observer.disconnect()
            this.observer = null
        }
    }

    /** 最近的可滚动祖先；没有时返回 null，按视口底部计算 */
    scrollParent = () => {
        let node = this.el.current && this.el.current.parentElement
        while (node && node !== document.body && node !== document.documentElement) {
            const overflowY = window.getComputedStyle(node).overflowY
            if (overflowY === 'auto' || overflowY === 'scroll') {
                return node
            }
            node = node.parentElement
        }
        return null
    }

    /**
     * 自身到容器之间各层盒子在下方占掉的 padding / border / margin 之和。
     * 卡片内边距、页签卡边框、页面留白都在这里面，不必逐层手算。
     */
    insetBelow = (el, container) => {
        let inset = 0
        let node = el.parentElement
        while (node && node !== container && node !== document.body && node !== document.documentElement) {
            const style = window.getComputedStyle(node)
            inset += (parseFloat(style.paddingBottom) || 0)
                + (parseFloat(style.borderBottomWidth) || 0)
                + (parseFloat(style.marginBottom) || 0)
            node = node.parentElement
        }
        return inset
    }

    measure = () => {
        const el = this.el.current
        // 未激活的页签 / 收起的抽屉没有布局盒：先按 minHeight 渲染，可见后由重渲染或 ResizeObserver 再量
        if (!el || !el.getClientRects().length) {
            return
        }
        const minHeight = this.props.minHeight || DEFAULT_MIN_HEIGHT
        const offset = this.props.offset || 0
        const container = this.scrollParent()
        const elRect = el.getBoundingClientRect()
        let available
        if (container) {
            const containerRect = container.getBoundingClientRect()
            const containerStyle = window.getComputedStyle(container)
            // 自身顶部在容器内容坐标里的位置：加上当前滚动量，滚动前后量出来的值一致
            const top = elRect.top - containerRect.top
                - (parseFloat(containerStyle.borderTopWidth) || 0)
                + (container.scrollTop || 0)
            available = container.clientHeight - top
                - (parseFloat(containerStyle.paddingBottom) || 0)
                - this.insetBelow(el, container)
        } else {
            available = (window.innerHeight || 0) - elRect.top - this.insetBelow(el, null)
        }
        const height = Math.max(minHeight, Math.floor(available - offset))
        const width = el.clientWidth
        if (Math.abs(height - this.state.height) > 1 || Math.abs(width - this.state.width) > 1) {
            this.setState({height, width})
        }
    }

    render() {
        const {children, minHeight, offset, style, ...rest} = this.props
        const {height, width} = this.state
        return <div ref={this.el}
                    style={{width: '100%', boxSizing: 'border-box', minHeight: height, ...style}}
                    {...rest}>
            {typeof children === 'function' ? children({height, width}) : children}
        </div>
    }
}
